package com.sepehr.prism.proto;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;

/**
 * Bencode codec (BEP 3). Values decode to Long, byte[], List&lt;Object&gt; and
 * Map&lt;String,Object&gt; (dictionary keys kept as ISO-8859-1 strings so raw
 * bytes round-trip). Encoding sorts dictionary keys by raw bytes, as the
 * spec requires. The decoder can report the raw byte span of the top-level
 * "info" value — the info-hash is the SHA-1 of exactly those bytes.
 */
public final class Bencode {
    private Bencode() {}

    public static final class Decoded {
        public Object value;
        /** Raw bytes of the top-level "info" dictionary value, or null. */
        public byte[] infoRaw;
    }

    public static Object decode(byte[] data) throws IOException {
        return decodeFull(data).value;
    }

    public static Decoded decodeFull(byte[] data) throws IOException {
        Parser p = new Parser(data);
        Decoded d = new Decoded();
        d.value = p.parseValue(true, d);
        if (p.pos != data.length)
            throw new IOException("trailing bytes after bencode value");
        return d;
    }

    /** Decode one value from a stream buffer starting at offset; returns
     *  the value and sets endOut[0] to the offset just past it. Used by the
     *  extension protocol where bencode is followed by raw metadata. */
    public static Object decodePrefix(byte[] data, int offset, int[] endOut)
            throws IOException {
        Parser p = new Parser(data);
        p.pos = offset;
        Object v = p.parseValue(false, null);
        endOut[0] = p.pos;
        return v;
    }

    private static final int MAX_DEPTH = 64;

    private static final class Parser {
        final byte[] data;
        int pos;
        int depth;
        Parser(byte[] data) { this.data = data; }

        Object parseValue(boolean top, Decoded out) throws IOException {
            if (depth > MAX_DEPTH) throw new IOException("bencode nesting too deep");
            if (pos >= data.length) throw new IOException("unexpected end of bencode");
            byte c = data[pos];
            if (c == 'i') {
                int end = indexOf((byte) 'e', pos);
                if (end < 0) throw new IOException("unterminated integer");
                String num = new String(data, pos + 1, end - pos - 1,
                        StandardCharsets.US_ASCII);
                if (num.isEmpty() || num.equals("-0")
                        || (num.length() > 1 && num.charAt(0) == '0')
                        || (num.length() > 2 && num.startsWith("-0")))
                    throw new IOException("invalid bencode integer: " + num);
                pos = end + 1;
                try { return Long.parseLong(num); }
                catch (NumberFormatException e) {
                    throw new IOException("invalid bencode integer: " + num);
                }
            }
            if (c == 'l') {
                pos++;
                depth++;
                try {
                    List<Object> list = new ArrayList<>();
                    while (pos < data.length && data[pos] != 'e')
                        list.add(parseValue(false, null));
                    if (pos >= data.length) throw new IOException("unterminated list");
                    pos++;
                    return list;
                } finally {
                    depth--;
                }
            }
            if (c == 'd') {
                pos++;
                depth++;
                try {
                    Map<String, Object> map = new LinkedHashMap<>();
                    while (pos < data.length && data[pos] != 'e') {
                        Object k = parseValue(false, null);
                        if (!(k instanceof byte[]))
                            throw new IOException("dictionary key is not a string");
                        String key = new String((byte[]) k, StandardCharsets.ISO_8859_1);
                        int valueStart = pos;
                        Object v = parseValue(false, null);
                        if (top && out != null && key.equals("info"))
                            out.infoRaw = Arrays.copyOfRange(data, valueStart, pos);
                        map.put(key, v);
                    }
                    if (pos >= data.length) throw new IOException("unterminated dictionary");
                    pos++;
                    return map;
                } finally {
                    depth--;
                }
            }
            if (c >= '0' && c <= '9') {
                int colon = indexOf((byte) ':', pos);
                if (colon < 0) throw new IOException("string without colon");
                String lenStr = new String(data, pos, colon - pos,
                        StandardCharsets.US_ASCII);
                long len;
                try { len = Long.parseLong(lenStr); }
                catch (NumberFormatException e) {
                    throw new IOException("invalid string length: " + lenStr);
                }
                int start = colon + 1;
                if (len < 0 || len > data.length - start)
                    throw new IOException("string length out of range: " + len);
                int end = start + (int) len;
                byte[] out2 = Arrays.copyOfRange(data, start, end);
                pos = end;
                return out2;
            }
            throw new IOException("invalid bencode byte: " + (char) c);
        }

        int indexOf(byte b, int from) {
            for (int i = from; i < data.length; i++) if (data[i] == b) return i;
            return -1;
        }
    }

    public static byte[] encode(Object value) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try { encodeInto(value, out); }
        catch (IOException e) { throw new IllegalStateException(e); }
        return out.toByteArray();
    }

    private static void encodeInto(Object value, OutputStream out) throws IOException {
        if (value instanceof Long || value instanceof Integer) {
            out.write('i');
            out.write(String.valueOf(((Number) value).longValue())
                    .getBytes(StandardCharsets.US_ASCII));
            out.write('e');
        } else if (value instanceof byte[]) {
            byte[] b = (byte[]) value;
            out.write(String.valueOf(b.length).getBytes(StandardCharsets.US_ASCII));
            out.write(':');
            out.write(b);
        } else if (value instanceof String) {
            encodeInto(((String) value).getBytes(StandardCharsets.UTF_8), out);
        } else if (value instanceof List) {
            out.write('l');
            for (Object o : (List<?>) value) encodeInto(o, out);
            out.write('e');
        } else if (value instanceof Map) {
            out.write('d');
            List<Map.Entry<?, ?>> entries =
                    new ArrayList<>(((Map<?, ?>) value).entrySet());
            entries.sort((a, b) -> compareBytes(keyBytes(a.getKey()),
                    keyBytes(b.getKey())));
            for (Map.Entry<?, ?> e : entries) {
                encodeInto(keyBytes(e.getKey()), out);
                encodeInto(e.getValue(), out);
            }
            out.write('e');
        } else {
            throw new IllegalArgumentException("cannot bencode " + value);
        }
    }

    private static byte[] keyBytes(Object key) {
        if (key instanceof byte[]) return (byte[]) key;
        return String.valueOf(key).getBytes(StandardCharsets.ISO_8859_1);
    }

    static int compareBytes(byte[] a, byte[] b) {
        int n = Math.min(a.length, b.length);
        for (int i = 0; i < n; i++) {
            int d = (a[i] & 0xff) - (b[i] & 0xff);
            if (d != 0) return d;
        }
        return a.length - b.length;
    }

    // ------------------------------------------------------------ accessors
    @SuppressWarnings("unchecked")
    public static Map<String, Object> dict(Object v) {
        return v instanceof Map ? (Map<String, Object>) v : null;
    }
    @SuppressWarnings("unchecked")
    public static List<Object> list(Object v) {
        return v instanceof List ? (List<Object>) v : null;
    }
    public static byte[] bytes(Map<String, Object> d, String key) {
        Object v = d == null ? null : d.get(key);
        return v instanceof byte[] ? (byte[]) v : null;
    }
    public static String str(Map<String, Object> d, String key) {
        byte[] b = bytes(d, key);
        return b == null ? null : new String(b, StandardCharsets.UTF_8);
    }
    public static long num(Map<String, Object> d, String key, long def) {
        Object v = d == null ? null : d.get(key);
        return v instanceof Number ? ((Number) v).longValue() : def;
    }
}
