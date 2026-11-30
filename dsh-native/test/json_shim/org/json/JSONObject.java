package org.json;

import java.util.*;

public class JSONObject {
    public static final Object NULL = new Object() {
        @Override public boolean equals(Object o) { return o == this || o == null; }
        @Override public String toString() { return "null"; }
    };
    private final LinkedHashMap<String, Object> map = new LinkedHashMap<>();

    public JSONObject() {}
    public JSONObject(String json) {
        JSONObject parsed = new JsonLexer(json).readObj();
        map.putAll(parsed.map);
    }

    public JSONObject put(String k, Object v) {
        if (v == null) map.remove(k);
        else map.put(k, v);
        return this;
    }
    public JSONObject put(String k, int v) { return put(k, Integer.valueOf(v)); }
    public JSONObject put(String k, long v) { return put(k, Long.valueOf(v)); }
    public JSONObject put(String k, double v) { return put(k, Double.valueOf(v)); }
    public JSONObject put(String k, boolean v) { return put(k, Boolean.valueOf(v)); }

    public boolean has(String k) { return map.containsKey(k); }
    public boolean isNull(String k) { Object v = map.get(k); return v == null || v == NULL; }
    public int length() { return map.size(); }
    public Iterator<String> keys() { return map.keySet().iterator(); }
    public Object get(String k) {
        if (!map.containsKey(k)) throw new JSONException("Missing " + k);
        return map.get(k);
    }
    public Object opt(String k) { return map.get(k); }
    public String getString(String k) { return String.valueOf(get(k)); }
    public String optString(String k) { return optString(k, ""); }
    public String optString(String k, String def) {
        Object v = map.get(k);
        return (v == null || v == NULL) ? def : String.valueOf(v);
    }
    public int getInt(String k) { return ((Number) get(k)).intValue(); }
    public int optInt(String k, int def) { Object v = map.get(k); return v instanceof Number ? ((Number) v).intValue() : def; }
    public long optLong(String k, long def) { Object v = map.get(k); return v instanceof Number ? ((Number) v).longValue() : def; }
    public double optDouble(String k, double def) { Object v = map.get(k); return v instanceof Number ? ((Number) v).doubleValue() : def; }
    public boolean optBoolean(String k, boolean def) { Object v = map.get(k); return v instanceof Boolean ? (Boolean) v : def; }
    public JSONObject optJSONObject(String k) { Object v = map.get(k); return v instanceof JSONObject ? (JSONObject) v : null; }
    public JSONObject getJSONObject(String k) { Object v = get(k); if (v instanceof JSONObject) return (JSONObject) v; throw new JSONException("Not obj: " + k); }
    public JSONArray optJSONArray(String k) { Object v = map.get(k); return v instanceof JSONArray ? (JSONArray) v : null; }

    public static String quote(String s) {
        if (s == null) return "\"\"";
        StringBuilder sb = new StringBuilder("\"");
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"': sb.append("\\\""); break;
                case '\\': sb.append("\\\\"); break;
                case '\b': sb.append("\\b"); break;
                case '\f': sb.append("\\f"); break;
                case '\n': sb.append("\\n"); break;
                case '\r': sb.append("\\r"); break;
                case '\t': sb.append("\\t"); break;
                default:
                    if (c < 0x20) sb.append(String.format("\\u%04x", (int) c));
                    else sb.append(c);
            }
        }
        return sb.append('"').toString();
    }

    static String formatVal(Object v) {
        if (v == null || v == NULL) return "null";
        if (v instanceof String) return quote((String) v);
        return String.valueOf(v);
    }

    public String toString(int indent) { return toString(); }
    @Override public String toString() {
        StringBuilder sb = new StringBuilder("{");
        boolean first = true;
        for (Map.Entry<String, Object> e : map.entrySet()) {
            if (!first) sb.append(',');
            first = false;
            sb.append(quote(e.getKey())).append(':').append(formatVal(e.getValue()));
        }
        return sb.append('}').toString();
    }
}
