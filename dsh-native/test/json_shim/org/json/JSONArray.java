package org.json;

import java.util.*;

public class JSONArray {
    private final ArrayList<Object> list = new ArrayList<>();

    public JSONArray() {}
    public JSONArray(String json) {
        list.addAll(new JsonLexer(json).readArr().list);
    }
    public JSONArray(Collection<?> c) {
        if (c != null) list.addAll(c);
    }

    public int length() { return list.size(); }
    public JSONArray put(Object v) { list.add(v == null ? JSONObject.NULL : v); return this; }
    public Object get(int i) { return list.get(i); }
    public Object opt(int i) { return (i >= 0 && i < list.size()) ? list.get(i) : null; }
    public JSONObject getJSONObject(int i) { return (JSONObject) list.get(i); }
    public JSONObject optJSONObject(int i) { Object v = opt(i); return v instanceof JSONObject ? (JSONObject) v : null; }

    public String toString(int indent) { return toString(); }
    @Override public String toString() {
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < list.size(); i++) {
            if (i > 0) sb.append(',');
            sb.append(JSONObject.formatVal(list.get(i)));
        }
        return sb.append(']').toString();
    }
}
