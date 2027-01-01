package com.sepehr.prism.core;

import java.util.*;

/**
 * Minimal JSON reader/writer (objects, arrays, strings, numbers, booleans,
 * null) so settings/list export-import and grabber-project persistence are
 * pure logic, JVM-testable, and identical on Android (no org.json there in
 * tests). Values map to Map/List/String/Double/Boolean/null.
 */
public final class Json {
    private Json() {}

    public static Object parse(String text) throws IllegalArgumentException {
        Parser p = new Parser(text == null ? "" : text);
        p.ws();
        Object v = p.value();
        p.ws();
        if (!p.end()) throw new IllegalArgumentException("trailing characters at " + p.pos);
        return v;
    }

    @SuppressWarnings("unchecked")
    public static Map<String, Object> parseObject(String text) {
        Object v = parse(text);
        if (!(v instanceof Map)) throw new IllegalArgumentException("not a JSON object");
        return (Map<String, Object>) v;
    }

    public static String write(Object value) {
        StringBuilder b = new StringBuilder();
        writeValue(b, value, 0);
        return b.toString();
    }

    private static void writeValue(StringBuilder b, Object v, int indent) {
        if (v == null) { b.append("null"); return; }
        if (v instanceof String) { writeString(b, (String) v); return; }
        if (v instanceof Boolean) { b.append(v); return; }
        if (v instanceof Number) {
            if (v instanceof Long || v instanceof Integer || v instanceof Short || v instanceof Byte) {
                b.append(v);
                return;
            }
            double d = ((Number) v).doubleValue();
            if (Double.isNaN(d) || Double.isInfinite(d)) { b.append("null"); return; }
            if (d == Math.floor(d) && d >= Long.MIN_VALUE && d <= Long.MAX_VALUE)
                b.append(String.valueOf((long) d));
            else b.append(String.valueOf(d));
            return;
        }
        if (v instanceof Map) {
            Map<?, ?> m = (Map<?, ?>) v;
            if (m.isEmpty()) { b.append("{}"); return; }
            b.append("{\n");
            boolean first = true;
            for (Map.Entry<?, ?> e : m.entrySet()) {
                if (!first) b.append(",\n");
                first = false;
                pad(b, indent + 1);
                writeString(b, String.valueOf(e.getKey()));
                b.append(": ");
                writeValue(b, e.getValue(), indent + 1);
            }
            b.append('\n'); pad(b, indent); b.append('}');
            return;
        }
        if (v instanceof List) {
            List<?> l = (List<?>) v;
            if (l.isEmpty()) { b.append("[]"); return; }
            boolean scalars = true;
            for (Object o : l) if (o instanceof Map || o instanceof List) scalars = false;
            if (scalars) {
                b.append('[');
                for (int i = 0; i < l.size(); i++) {
                    if (i > 0) b.append(", ");
                    writeValue(b, l.get(i), indent);
                }
                b.append(']');
                return;
            }
            b.append("[\n");
            for (int i = 0; i < l.size(); i++) {
                if (i > 0) b.append(",\n");
                pad(b, indent + 1);
                writeValue(b, l.get(i), indent + 1);
            }
            b.append('\n'); pad(b, indent); b.append(']');
            return;
        }
        writeString(b, String.valueOf(v));
    }

    private static void pad(StringBuilder b, int indent) {
        for (int i = 0; i < indent; i++) b.append("  ");
    }

    private static void writeString(StringBuilder b, String s) {
        b.append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"': b.append("\\\""); break;
                case '\\': b.append("\\\\"); break;
                case '\n': b.append("\\n"); break;
                case '\r': b.append("\\r"); break;
                case '\t': b.append("\\t"); break;
                case '\b': b.append("\\b"); break;
                case '\f': b.append("\\f"); break;
                default:
                    if (c < 0x20) b.append(String.format(Locale.ROOT, "\\u%04x", (int) c));
                    else b.append(c);
            }
        }
        b.append('"');
    }

    // ------------------------------------------------------------- helpers
    public static String str(Map<String, Object> m, String key, String def) {
        Object v = m == null ? null : m.get(key);
        return v instanceof String ? (String) v : def;
    }
    public static long num(Map<String, Object> m, String key, long def) {
        Object v = m == null ? null : m.get(key);
        return v instanceof Number ? ((Number) v).longValue() : def;
    }
    public static boolean bool(Map<String, Object> m, String key, boolean def) {
        Object v = m == null ? null : m.get(key);
        return v instanceof Boolean ? (Boolean) v : def;
    }
    @SuppressWarnings("unchecked")
    public static List<Object> list(Map<String, Object> m, String key) {
        Object v = m == null ? null : m.get(key);
        return v instanceof List ? (List<Object>) v : Collections.<Object>emptyList();
    }
    @SuppressWarnings("unchecked")
    public static Map<String, Object> obj(Object v) {
        return v instanceof Map ? (Map<String, Object>) v : null;
    }

    private static final class Parser {
        final String s; int pos;
        Parser(String s) { this.s = s; }
        boolean end() { return pos >= s.length(); }
        void ws() { while (!end() && Character.isWhitespace(s.charAt(pos))) pos++; }
        char peek() {
            if (end()) throw new IllegalArgumentException("unexpected end of JSON");
            return s.charAt(pos);
        }
        Object value() {
            char c = peek();
            if (c == '{') return object();
            if (c == '[') return array();
            if (c == '"') return string();
            if (s.startsWith("true", pos)) { pos += 4; return Boolean.TRUE; }
            if (s.startsWith("false", pos)) { pos += 5; return Boolean.FALSE; }
            if (s.startsWith("null", pos)) { pos += 4; return null; }
            return number();
        }
        Map<String, Object> object() {
            Map<String, Object> m = new LinkedHashMap<>();
            pos++; ws();
            if (!end() && s.charAt(pos) == '}') { pos++; return m; }
            while (true) {
                ws();
                String key = string();
                ws();
                if (peek() != ':') throw new IllegalArgumentException("expected ':' at " + pos);
                pos++; ws();
                m.put(key, value());
                ws();
                char c = peek(); pos++;
                if (c == '}') return m;
                if (c != ',') throw new IllegalArgumentException("expected ',' at " + (pos - 1));
            }
        }
        List<Object> array() {
            List<Object> l = new ArrayList<>();
            pos++; ws();
            if (!end() && s.charAt(pos) == ']') { pos++; return l; }
            while (true) {
                ws();
                l.add(value());
                ws();
                char c = peek(); pos++;
                if (c == ']') return l;
                if (c != ',') throw new IllegalArgumentException("expected ',' at " + (pos - 1));
            }
        }
        String string() {
            if (peek() != '"') throw new IllegalArgumentException("expected string at " + pos);
            pos++;
            StringBuilder b = new StringBuilder();
            while (true) {
                if (end()) throw new IllegalArgumentException("unterminated string");
                char c = s.charAt(pos++);
                if (c == '"') return b.toString();
                if (c == '\\') {
                    if (end()) throw new IllegalArgumentException("bad escape");
                    char e = s.charAt(pos++);
                    switch (e) {
                        case '"': b.append('"'); break;
                        case '\\': b.append('\\'); break;
                        case '/': b.append('/'); break;
                        case 'b': b.append('\b'); break;
                        case 'f': b.append('\f'); break;
                        case 'n': b.append('\n'); break;
                        case 'r': b.append('\r'); break;
                        case 't': b.append('\t'); break;
                        case 'u':
                            if (pos + 4 > s.length()) throw new IllegalArgumentException("bad \\u");
                            b.append((char) Integer.parseInt(s.substring(pos, pos + 4), 16));
                            pos += 4;
                            break;
                        default: throw new IllegalArgumentException("bad escape \\" + e);
                    }
                } else b.append(c);
            }
        }
        Number number() {
            int start = pos;
            boolean isFloat = false;
            while (!end()) {
                char ch = s.charAt(pos);
                if ("-+0123456789.eE".indexOf(ch) < 0) break;
                if (ch == '.' || ch == 'e' || ch == 'E') isFloat = true;
                pos++;
            }
            if (start == pos) throw new IllegalArgumentException("bad value at " + pos);
            String tok = s.substring(start, pos);
            if (!isFloat) {
                try { return Long.parseLong(tok); } catch (NumberFormatException ignored) {}
            }
            try { return Double.parseDouble(tok); }
            catch (NumberFormatException e) { throw new IllegalArgumentException("bad number at " + start); }
        }
    }
}
