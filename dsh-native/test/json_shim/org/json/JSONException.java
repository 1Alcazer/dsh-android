package org.json;

import java.util.*;

public class JSONException extends RuntimeException {
    public JSONException(String msg) { super(msg); }
}

class JsonLexer {
    final String s;
    int i = 0;
    JsonLexer(String s) { this.s = s; }
    void ws() { while (i < s.length() && Character.isWhitespace(s.charAt(i))) i++; }
    char peek() { ws(); return i < s.length() ? s.charAt(i) : 0; }
    Object readVal() {
        ws();
        if (i >= s.length()) throw new JSONException("EOF");
        char c = s.charAt(i);
        if (c == '{') return readObj();
        if (c == '[') return readArr();
        if (c == '"') return readStr();
        if (c == 't' && s.startsWith("true", i)) { i += 4; return Boolean.TRUE; }
        if (c == 'f' && s.startsWith("false", i)) { i += 5; return Boolean.FALSE; }
        if (c == 'n' && s.startsWith("null", i)) { i += 4; return JSONObject.NULL; }
        int start = i;
        if (c == '-') i++;
        while (i < s.length() && "0123456789.eE+-".indexOf(s.charAt(i)) >= 0) i++;
        String num = s.substring(start, i);
        if (num.isEmpty()) throw new JSONException("Unexpected char: " + c);
        if (num.indexOf('.') >= 0 || num.indexOf('e') >= 0 || num.indexOf('E') >= 0) return Double.valueOf(num);
        long l = Long.parseLong(num);
        return (l >= Integer.MIN_VALUE && l <= Integer.MAX_VALUE) ? (Object) Integer.valueOf((int) l) : Long.valueOf(l);
    }
    String readStr() {
        i++; // skip '"'
        StringBuilder sb = new StringBuilder();
        while (i < s.length()) {
            char c = s.charAt(i++);
            if (c == '"') return sb.toString();
            if (c == '\\' && i < s.length()) {
                char e = s.charAt(i++);
                switch (e) {
                    case '"': case '\\': case '/': sb.append(e); break;
                    case 'b': sb.append('\b'); break;
                    case 'f': sb.append('\f'); break;
                    case 'n': sb.append('\n'); break;
                    case 'r': sb.append('\r'); break;
                    case 't': sb.append('\t'); break;
                    case 'u': sb.append((char) Integer.parseInt(s.substring(i, i + 4), 16)); i += 4; break;
                    default: sb.append(e);
                }
            } else sb.append(c);
        }
        throw new JSONException("Unterminated string");
    }
    JSONObject readObj() {
        JSONObject o = new JSONObject();
        i++; // '{'
        if (peek() == '}') { i++; return o; }
        while (true) {
            if (peek() != '"') throw new JSONException("Expected key");
            String k = readStr();
            if (peek() != ':') throw new JSONException("Expected :");
            i++;
            o.put(k, readVal());
            char sep = peek();
            if (sep == '}') { i++; return o; }
            if (sep != ',') throw new JSONException("Expected , or }");
            i++;
        }
    }
    JSONArray readArr() {
        JSONArray a = new JSONArray();
        i++; // '['
        if (peek() == ']') { i++; return a; }
        while (true) {
            a.put(readVal());
            char sep = peek();
            if (sep == ']') { i++; return a; }
            if (sep != ',') throw new JSONException("Expected , or ]");
            i++;
        }
    }
}
