//! Compact zero-dependency recursive-descent JSON value, parser, and serializer.

use std::collections::BTreeMap;

#[derive(Clone, Debug, PartialEq)]
pub enum Json {
    Null,
    Bool(bool),
    Num(f64),
    Str(String),
    Arr(Vec<Json>),
    Obj(BTreeMap<String, Json>),
}

impl Json {
    pub fn obj() -> Self {
        Json::Obj(BTreeMap::new())
    }
    pub fn arr() -> Self {
        Json::Arr(Vec::new())
    }
    pub fn get(&self, key: &str) -> Option<&Json> {
        match self {
            Json::Obj(m) => m.get(key),
            _ => None,
        }
    }
    pub fn as_str(&self) -> Option<&str> {
        match self {
            Json::Str(s) => Some(s.as_str()),
            _ => None,
        }
    }
    pub fn as_i64(&self) -> Option<i64> {
        match self {
            Json::Num(n) => Some(*n as i64),
            _ => None,
        }
    }
    pub fn as_f64(&self) -> Option<f64> {
        match self {
            Json::Num(n) => Some(*n),
            _ => None,
        }
    }
    pub fn as_bool(&self) -> Option<bool> {
        match self {
            Json::Bool(b) => Some(*b),
            _ => None,
        }
    }
    pub fn as_arr(&self) -> Option<&[Json]> {
        match self {
            Json::Arr(a) => Some(a.as_slice()),
            _ => None,
        }
    }
    pub fn as_obj_mut(&mut self) -> Option<&mut BTreeMap<String, Json>> {
        match self {
            Json::Obj(m) => Some(m),
            _ => None,
        }
    }
    pub fn set(&mut self, k: impl Into<String>, v: Json) {
        if let Json::Obj(m) = self {
            m.insert(k.into(), v);
        }
    }

    pub fn parse(input: &str) -> Result<Json, String> {
        let mut p = Parser { b: input.as_bytes(), i: 0 };
        p.ws();
        let v = p.value(0)?;
        p.ws();
        Ok(v)
    }

    pub fn to_json(&self) -> String {
        let mut out = String::with_capacity(128);
        self.write_to(&mut out);
        out
    }

    pub fn write_to(&self, out: &mut String) {
        match self {
            Json::Null => out.push_str("null"),
            Json::Bool(true) => out.push_str("true"),
            Json::Bool(false) => out.push_str("false"),
            Json::Num(n) => {
                if n.is_finite() {
                    if n.fract() == 0.0 && *n >= (i64::MIN as f64) && *n <= (i64::MAX as f64) {
                        out.push_str(&format!("{}", *n as i64));
                    } else {
                        out.push_str(&format!("{}", n));
                    }
                } else {
                    out.push_str("null");
                }
            }
            Json::Str(s) => write_escaped(s, out),
            Json::Arr(a) => {
                out.push('[');
                for (idx, v) in a.iter().enumerate() {
                    if idx > 0 { out.push(','); }
                    v.write_to(out);
                }
                out.push(']');
            }
            Json::Obj(m) => {
                out.push('{');
                for (idx, (k, v)) in m.iter().enumerate() {
                    if idx > 0 { out.push(','); }
                    write_escaped(k, out);
                    out.push(':');
                    v.write_to(out);
                }
                out.push('}');
            }
        }
    }
}

pub fn write_escaped(s: &str, out: &mut String) {
    out.push('"');
    for ch in s.chars() {
        match ch {
            '"' => out.push_str("\\\""),
            '\\' => out.push_str("\\\\"),
            '\n' => out.push_str("\\n"),
            '\r' => out.push_str("\\r"),
            '\t' => out.push_str("\\t"),
            c if (c as u32) < 0x20 => {
                out.push_str(&format!("\\u{:04x}", c as u32));
            }
            c => out.push(c),
        }
    }
    out.push('"');
}

struct Parser<'a> {
    b: &'a [u8],
    i: usize,
}

impl<'a> Parser<'a> {
    fn ws(&mut self) {
        while self.i < self.b.len() && matches!(self.b[self.i], b' ' | b'\t' | b'\r' | b'\n') {
            self.i += 1;
        }
    }
    fn peek(&self) -> Option<u8> {
        self.b.get(self.i).copied()
    }
    fn value(&mut self, depth: usize) -> Result<Json, String> {
        if depth > 64 { return Err("JSON depth limit".into()); }
        self.ws();
        match self.peek().ok_or_else(|| "unexpected EOF".to_string())? {
            b'{' => self.obj(depth + 1),
            b'[' => self.arr(depth + 1),
            b'"' => Ok(Json::Str(self.string()?)),
            b't' => {
                if self.b[self.i..].starts_with(b"true") { self.i += 4; Ok(Json::Bool(true)) }
                else { Err("invalid true".into()) }
            }
            b'f' => {
                if self.b[self.i..].starts_with(b"false") { self.i += 5; Ok(Json::Bool(false)) }
                else { Err("invalid false".into()) }
            }
            b'n' => {
                if self.b[self.i..].starts_with(b"null") { self.i += 4; Ok(Json::Null) }
                else { Err("invalid null".into()) }
            }
            b'-' | b'0'..=b'9' => self.num(),
            c => Err(format!("unexpected char '{}'", c as char)),
        }
    }
    fn obj(&mut self, depth: usize) -> Result<Json, String> {
        self.i += 1;
        self.ws();
        let mut m = BTreeMap::new();
        if self.peek() == Some(b'}') { self.i += 1; return Ok(Json::Obj(m)); }
        loop {
            self.ws();
            if self.peek() != Some(b'"') { return Err("expected string key".into()); }
            let k = self.string()?;
            self.ws();
            if self.peek() != Some(b':') { return Err("expected ':'".into()); }
            self.i += 1;
            let v = self.value(depth)?;
            m.insert(k, v);
            self.ws();
            match self.peek() {
                Some(b',') => { self.i += 1; }
                Some(b'}') => { self.i += 1; break; }
                _ => return Err("expected ',' or '}'".into()),
            }
        }
        Ok(Json::Obj(m))
    }
    fn arr(&mut self, depth: usize) -> Result<Json, String> {
        self.i += 1;
        self.ws();
        let mut a = Vec::new();
        if self.peek() == Some(b']') { self.i += 1; return Ok(Json::Arr(a)); }
        loop {
            let v = self.value(depth)?;
            a.push(v);
            self.ws();
            match self.peek() {
                Some(b',') => { self.i += 1; }
                Some(b']') => { self.i += 1; break; }
                _ => return Err("expected ',' or ']'".into()),
            }
        }
        Ok(Json::Arr(a))
    }
    fn string(&mut self) -> Result<String, String> {
        self.i += 1;
        let mut s = String::new();
        while self.i < self.b.len() {
            let c = self.b[self.i];
            self.i += 1;
            if c == b'"' { return Ok(s); }
            if c == b'\\' {
                let esc = *self.b.get(self.i).ok_or("unterminated escape")?;
                self.i += 1;
                match esc {
                    b'"' => s.push('"'),
                    b'\\' => s.push('\\'),
                    b'/' => s.push('/'),
                    b'n' => s.push('\n'),
                    b'r' => s.push('\r'),
                    b't' => s.push('\t'),
                    b'b' => s.push('\x08'),
                    b'f' => s.push('\x0c'),
                    b'u' => {
                        if self.i + 4 > self.b.len() { return Err("bad \\u escape".into()); }
                        let hex = std::str::from_utf8(&self.b[self.i..self.i + 4]).map_err(|_| "utf8")?;
                        let code = u32::from_str_radix(hex, 16).map_err(|_| "hex")?;
                        self.i += 4;
                        if (0xD800..=0xDBFF).contains(&code) && self.i + 6 <= self.b.len() && &self.b[self.i..self.i+2] == b"\\u" {
                            if let Ok(low_hex) = std::str::from_utf8(&self.b[self.i+2..self.i+6]) {
                                if let Ok(low) = u32::from_str_radix(low_hex, 16) {
                                    if (0xDC00..=0xDFFF).contains(&low) {
                                        self.i += 6;
                                        let combined = 0x10000 + (((code - 0xD800) << 10) | (low - 0xDC00));
                                        if let Some(ch) = char::from_u32(combined) { s.push(ch); continue; }
                                    }
                                }
                            }
                        }
                        if let Some(ch) = char::from_u32(code) { s.push(ch); }
                    }
                    other => s.push(other as char),
                }
            } else {
                // Fast UTF-8 sequence copy
                let start = self.i - 1;
                if c < 0x80 {
                    s.push(c as char);
                } else {
                    let seq_len = if c & 0xE0 == 0xC0 { 2 } else if c & 0xF0 == 0xE0 { 3 } else { 4 };
                    let end = (start + seq_len).min(self.b.len());
                    if let Ok(chunk) = std::str::from_utf8(&self.b[start..end]) {
                        s.push_str(chunk);
                    }
                    self.i = end;
                }
            }
        }
        Err("unterminated string".into())
    }
    fn num(&mut self) -> Result<Json, String> {
        let start = self.i;
        if self.b[self.i] == b'-' { self.i += 1; }
        while self.i < self.b.len() && matches!(self.b[self.i], b'0'..=b'9' | b'.' | b'e' | b'E' | b'+' | b'-') {
            self.i += 1;
        }
        let s = std::str::from_utf8(&self.b[start..self.i]).map_err(|_| "num")?;
        let v: f64 = s.parse().map_err(|_| format!("invalid num '{}'", s))?;
        Ok(Json::Num(v))
    }
}
