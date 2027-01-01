package com.sepehr.prism.core;

import java.util.*;
import java.util.regex.*;

/**
 * Batch URL pattern expansion, exact port of upstream
 * crates/prism-engine/src/util.rs expand_batch_pattern:
 * [1-10], [001-100] zero-padded, [1-10:2] step, descending [10-1],
 * [a-z]/[A-F] letters (step allowed), cartesian product for several
 * ranges (leftmost slowest), non-range brackets (IPv6 [::1]) literal,
 * limit 10000. Android-independent for JVM tests.
 */
public final class Batch {
    private Batch() {}
    public static final int MAX_EXPANSION = 10000;

    public static final class BatchException extends Exception {
        public BatchException(String m) { super(m); }
    }

    public static List<String> expand(String pattern) throws BatchException {
        List<Object> parts = parse(pattern); // String literal or List<String> choices
        long count = 1;
        for (Object p : parts) {
            if (p instanceof List) {
                int sz = ((List<?>) p).size();
                if (sz == 0) { count = 0; break; }
                if (count > MAX_EXPANSION / sz)
                    throw new BatchException("pattern exceeds limit of " + MAX_EXPANSION + " URLs");
                count *= sz;
            }
        }
        if (count > MAX_EXPANSION)
            throw new BatchException("pattern expands to " + count + " URLs (limit " + MAX_EXPANSION + ")");
        List<String> out = new ArrayList<>();
        out.add("");
        for (Object p : parts) {
            if (p instanceof String) {
                for (int i = 0; i < out.size(); i++) out.set(i, out.get(i) + p);
            } else {
                @SuppressWarnings("unchecked") List<String> choices = (List<String>) p;
                List<String> next = new ArrayList<>(out.size() * choices.size());
                for (String prefix : out) for (String c : choices) next.add(prefix + c);
                out = next;
            }
        }
        return out;
    }

    private static List<Object> parse(String pattern) throws BatchException {
        List<Object> parts = new ArrayList<>();
        StringBuilder lit = new StringBuilder();
        String rest = pattern;
        while (true) {
            int open = rest.indexOf('[');
            if (open < 0) break;
            lit.append(rest, 0, open);
            String after = rest.substring(open + 1);
            int close = after.indexOf(']');
            if (close >= 0) {
                String inner = after.substring(0, close);
                List<String> choices = parseRange(inner);
                if (choices != null) {
                    if (lit.length() > 0) { parts.add(lit.toString()); lit.setLength(0); }
                    parts.add(choices);
                } else {
                    lit.append('[').append(inner).append(']');
                }
                rest = after.substring(close + 1);
            } else {
                lit.append(rest.substring(open));
                rest = "";
            }
        }
        lit.append(rest);
        if (lit.length() > 0) parts.add(lit.toString());
        return parts;
    }

    /** Null when inner is not range syntax at all (kept literal, upstream). */
    private static List<String> parseRange(String inner) throws BatchException {
        String range = inner, stepStr = null;
        int colon = inner.indexOf(':');
        if (colon >= 0) { range = inner.substring(0, colon); stepStr = inner.substring(colon + 1); }
        int dash = range.indexOf('-');
        if (dash < 0) return null;
        String a = range.substring(0, dash), b = range.substring(dash + 1);
        long step;
        if (stepStr == null) step = 1;
        else if (!stepStr.isEmpty() && allDigits(stepStr)) {
            try { step = Long.parseLong(stepStr); }
            catch (NumberFormatException e) { throw invalid(inner); }
        } else return null;
        if (allDigits(a) && !a.isEmpty() && allDigits(b) && !b.isEmpty()) {
            if (step == 0) throw invalid(inner);
            long x, y;
            try { x = Long.parseLong(a); y = Long.parseLong(b); }
            catch (NumberFormatException e) { throw invalid(inner); }
            int width = (a.length() > 1 && a.startsWith("0")) || (b.length() > 1 && b.startsWith("0"))
                    ? Math.max(a.length(), b.length()) : 0;
            long span = Math.abs(x - y) / step + 1;
            if (span > MAX_EXPANSION)
                throw new BatchException("pattern expands to " + span + " URLs (limit " + MAX_EXPANSION + ")");
            List<String> out = new ArrayList<>();
            for (long i = 0; i < span; i++) {
                long v = x <= y ? x + i * step : x - i * step;
                String s = String.valueOf(v);
                while (s.length() < width) s = "0" + s;
                out.add(s);
            }
            return out;
        }
        if (a.length() == 1 && b.length() == 1
                && isAsciiLetter(a.charAt(0)) && isAsciiLetter(b.charAt(0))) {
            char ca = a.charAt(0), cb = b.charAt(0);
            boolean aUpper = ca >= 'A' && ca <= 'Z', bUpper = cb >= 'A' && cb <= 'Z';
            if (aUpper != bUpper) throw invalid(inner); // mixed case (upstream)
            if (step == 0) throw invalid(inner);
            long span = Math.abs(ca - cb) / step + 1;
            List<String> out = new ArrayList<>();
            for (long i = 0; i < span; i++)
                out.add(String.valueOf((char) (ca <= cb ? ca + i * step : ca - i * step)));
            return out;
        }
        return null;
    }

    private static BatchException invalid(String inner) {
        return new BatchException("invalid range [" + inner + "]");
    }
    private static boolean allDigits(String s) {
        for (int i = 0; i < s.length(); i++) if (!Character.isDigit(s.charAt(i))) return false;
        return true;
    }
    private static boolean isAsciiLetter(char c) {
        return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z');
    }

    private static final Pattern URL_RE = Pattern.compile("https?://[^\\s\"'<>]+");

    /** Every http(s) address found in any text (upstream "Paste a list" /
     *  text-file import), de-duplicated, order kept. Trailing punctuation
     *  that is almost never part of a URL is trimmed. */
    public static List<String> extractUrls(String text) {
        List<String> out = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        if (text == null) return out;
        Matcher m = URL_RE.matcher(text);
        while (m.find()) {
            String u = m.group();
            while (!u.isEmpty() && ".,;:!?)]}\u00bb".indexOf(u.charAt(u.length() - 1)) >= 0)
                u = u.substring(0, u.length() - 1);
            if (u.length() > 8 && seen.add(u)) out.add(u);
        }
        return out;
    }
}
