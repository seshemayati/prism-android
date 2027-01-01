package com.sepehr.prism.core;

import java.io.UnsupportedEncodingException;
import java.net.URLDecoder;
import java.util.*;
import java.util.regex.*;

/**
 * IDM-style "all links / parts" import: paste any text a site gives you
 * ("تمام لینک‌ها برای IDM" — all the part links together, HTML anchors,
 * markdown, or mixed with page text) and Prism extracts every link,
 * recognizes part series (part1/part2, .part01.rar, .001/.002, CD1/CD2,
 * file-1/file-2), sorts them in part order, groups each series and
 * warns about missing part numbers. Android-independent for JVM tests.
 */
public final class AllLinks {
    private AllLinks() {}

    public static final class Entry {
        public final String url;
        public final String fileName;
        /** Part number, or -1 when the file is not a numbered part. */
        public final int part;
        /** Series identity (template with the number masked), "" if none. */
        public final String seriesKey;
        /** Human series name, e.g. "Movie.2024.part#.rar" -> base name. */
        public final String seriesName;
        public long size = -1; // filled by optional lazy probing in the UI

        Entry(String url, String fileName, int part, String seriesKey,
              String seriesName) {
            this.url = url; this.fileName = fileName; this.part = part;
            this.seriesKey = seriesKey; this.seriesName = seriesName;
        }
        public boolean isPart() { return part > 0 && !seriesKey.isEmpty(); }
    }

    public static final class Group {
        public final String key;
        public final String name;
        public final List<Entry> entries = new ArrayList<>();
        public final List<Integer> missing = new ArrayList<>();
        Group(String key, String name) { this.key = key; this.name = name; }
        public boolean isSeries() { return entries.size() > 1
                || (entries.size() == 1 && entries.get(0).isPart()); }
    }

    public static final class Result {
        /** Entries in display order: series grouped, parts ascending. */
        public final List<Entry> entries = new ArrayList<>();
        public final List<Group> groups = new ArrayList<>();
        public int duplicatesRemoved;
        public boolean hasMissingParts() {
            for (Group g : groups) if (!g.missing.isEmpty()) return true;
            return false;
        }
    }

    // ------------------------------------------------------------ extract
    private static final Pattern HREF = Pattern.compile(
            "(?i)(?:href|src)\\s*=\\s*[\"']([^\"']+)[\"']");
    private static final Pattern MARKDOWN = Pattern.compile(
            "\\]\\(\\s*<?((?:https?|ftps?)://[^\\s)>]+|magnet:\\?[^\\s)>]+)>?\\s*\\)");
    private static final Pattern BARE = Pattern.compile(
            "(?i)(?:https?|ftps?)://[^\\s\"'<>\\[\\]{}|\\\\^`\u060c\u061b\u061f\u00ab\u00bb]+"
                    + "|magnet:\\?[^\\s\"'<>\\[\\]{}|\\\\^`\u060c\u061b\u061f\u00ab\u00bb]+");

    /** Every http/https/ftp/ftps/magnet link in any text, de-duplicated. */
    public static List<String> extract(String text) {
        return extract(text, true);
    }

    static List<String> extract(String text, boolean dedupe) {
        List<String> out = new ArrayList<>();
        if (text == null || text.trim().isEmpty()) return out;
        String decoded = decodeEntities(text);
        // Collect with positions so HTML/markdown/bare merge in text order.
        TreeMap<Integer, String> found = new TreeMap<>();
        collect(found, HREF, decoded, true);
        collect(found, MARKDOWN, decoded, true);
        collect(found, BARE, decoded, false);
        Set<String> seen = new HashSet<>();
        for (String raw : found.values()) {
            String url = clean(raw);
            if (url == null) continue;
            if (!dedupe || seen.add(url)) out.add(url);
        }
        return out;
    }

    private static void collect(TreeMap<Integer, String> found,
                                Pattern pattern, String text, boolean hasGroup) {
        Matcher m = pattern.matcher(text);
        while (m.find()) {
            String candidate = hasGroup ? m.group(1) : m.group();
            if (candidate == null) candidate = m.group();
            candidate = candidate.trim();
            String lower = candidate.toLowerCase(Locale.ROOT);
            if (!(lower.startsWith("http://") || lower.startsWith("https://")
                    || lower.startsWith("ftp://") || lower.startsWith("ftps://")
                    || lower.startsWith("magnet:")))
                continue; // relative hrefs, javascript:, mailto:, #anchors
            // Same position from several patterns: keep the longest.
            String prev = found.get(m.start());
            if (prev == null || candidate.length() > prev.length())
                found.put(m.start(), candidate);
        }
    }

    /** Trims punctuation that belongs to the surrounding text, not the URL. */
    static String clean(String url) {
        if (url == null) return null;
        url = decodeEntities(url.trim());
        // Strip wrapping quotes/brackets left by site text.
        while (url.length() > 1 && "\"'«»<>".indexOf(url.charAt(0)) >= 0)
            url = url.substring(1);
        boolean changed = true;
        while (changed && !url.isEmpty()) {
            changed = false;
            char last = url.charAt(url.length() - 1);
            if (".,;:!?\"'»\u060c\u061b\u061f".indexOf(last) >= 0) {
                url = url.substring(0, url.length() - 1); changed = true;
            } else if (last == ')' && count(url, '(') < count(url, ')')) {
                url = url.substring(0, url.length() - 1); changed = true;
            } else if (last == ']' && count(url, '[') < count(url, ']')) {
                url = url.substring(0, url.length() - 1); changed = true;
            } else if (last == '}' && count(url, '{') < count(url, '}')) {
                url = url.substring(0, url.length() - 1); changed = true;
            }
        }
        String lower = url.toLowerCase(Locale.ROOT);
        if (!(lower.startsWith("http://") || lower.startsWith("https://")
                || lower.startsWith("ftp://") || lower.startsWith("ftps://")
                || lower.startsWith("magnet:?")))
            return null;
        if (url.contains(" ")) return null;
        return url;
    }

    private static int count(String s, char c) {
        int n = 0;
        for (int i = 0; i < s.length(); i++) if (s.charAt(i) == c) n++;
        return n;
    }

    static String decodeEntities(String text) {
        return text.replace("&amp;", "&").replace("&#38;", "&")
                .replace("&#x26;", "&").replace("&quot;", "\"")
                .replace("&#39;", "'").replace("&apos;", "'")
                .replace("&lt;", "<").replace("&gt;", ">");
    }

    // ------------------------------------------------------------- analyze
    /** Extract + recognize series + sort/group + missing-part detection. */
    public static Result analyze(String text) {
        return analyzeUrls(extract(text, false));
    }

    public static Result analyzeUrls(List<String> urls) {
        Result result = new Result();
        Set<String> seen = new HashSet<>();
        List<Entry> entries = new ArrayList<>();
        for (String url : urls) {
            String cleaned = clean(url);
            if (cleaned == null) continue;
            if (!seen.add(cleaned)) { result.duplicatesRemoved++; continue; }
            entries.add(describe(cleaned));
        }
        // A generic "-1/-2" suffix only counts as a series when at least
        // two files share the template; explicit part/CD/.001 always do.
        Map<String, Integer> templateCounts = new HashMap<>();
        for (Entry e : entries)
            if (!e.seriesKey.isEmpty())
                templateCounts.merge(e.seriesKey, 1, Integer::sum);
        List<Entry> normalized = new ArrayList<>();
        for (Entry e : entries) {
            if (!e.seriesKey.isEmpty() && e.seriesKey.startsWith("generic:")
                    && templateCounts.getOrDefault(e.seriesKey, 0) < 2)
                normalized.add(new Entry(e.url, e.fileName, -1, "", ""));
            else normalized.add(e);
        }
        // Group, keeping first-appearance order of each series; singles
        // keep their relative order after/between groups by first sight.
        Map<String, Group> byKey = new LinkedHashMap<>();
        List<Object> order = new ArrayList<>(); // Group or Entry (single)
        for (Entry e : normalized) {
            if (e.isPart()) {
                Group g = byKey.get(e.seriesKey);
                if (g == null) {
                    g = new Group(e.seriesKey, e.seriesName);
                    byKey.put(e.seriesKey, g);
                    order.add(g);
                }
                g.entries.add(e);
            } else order.add(e);
        }
        for (Object o : order) {
            if (o instanceof Group) {
                Group g = (Group) o;
                g.entries.sort(Comparator.comparingInt(e -> e.part));
                computeMissing(g);
                result.groups.add(g);
                result.entries.addAll(g.entries);
            } else {
                Entry e = (Entry) o;
                Group g = new Group("", e.fileName);
                g.entries.add(e);
                result.groups.add(g);
                result.entries.add(e);
            }
        }
        return result;
    }

    private static void computeMissing(Group g) {
        if (g.entries.size() < 2 && g.entries.get(0).part <= 1) return;
        Set<Integer> present = new HashSet<>();
        int max = 0;
        for (Entry e : g.entries) { present.add(e.part); max = Math.max(max, e.part); }
        for (int i = 1; i <= max; i++)
            if (!present.contains(i)) g.missing.add(i);
    }

    // -------------------------------------------------------- part patterns
    private static final Pattern[] PART_PATTERNS = {
        // name.part01.rar / name.part1 / name_part-02.zip
        Pattern.compile("(?i)^(.*?)[._\\- ]part[._\\- ]?(\\d{1,4})((?:\\.[a-z0-9]{1,10})*)$"),
        // name.001 / name.rar.002 (split archives)
        Pattern.compile("(?i)^(.*?)\\.(\\d{3})$"),
        // name.CD1.avi / name-cd-2 / name.Disc3.mkv
        Pattern.compile("(?i)^(.*?)[._\\- ](?:cd|disc|disk)[._\\- ]?(\\d{1,3})((?:\\.[a-z0-9]{1,10})*)$"),
        // file1.zip / file-01.zip / file_2.zip (generic, needs a sibling)
        Pattern.compile("(?i)^(.*?\\D)[._\\-]?(\\d{1,4})((?:\\.[a-z0-9]{1,10})+)$"),
    };
    private static final String[] PATTERN_KIND = {"part", "split", "cd", "generic"};

    static Entry describe(String url) {
        String fileName = fileNameOf(url);
        String dir = directoryOf(url);
        for (int i = 0; i < PART_PATTERNS.length; i++) {
            Matcher m = PART_PATTERNS[i].matcher(fileName);
            if (!m.matches()) continue;
            String base = m.group(1);
            int part;
            try { part = Integer.parseInt(m.group(2)); }
            catch (NumberFormatException e) { continue; }
            if (part <= 0 || part > 9999) continue;
            String ext = m.groupCount() >= 3 && m.group(3) != null ? m.group(3) : "";
            // Generic numbers that look like years/resolutions are not parts.
            if (PATTERN_KIND[i].equals("generic")
                    && (part >= 1900 && part <= 2099 || part == 480 || part == 720
                        || part == 1080 || part == 2160))
                continue;
            if (base.replaceAll("[._\\- ]", "").isEmpty()) continue;
            String template = (base + "#" + ext).toLowerCase(Locale.ROOT);
            String key = PATTERN_KIND[i] + ":" + template;
            String seriesName = base.replaceAll("[._\\- ]+$", "") + ext;
            return new Entry(url, fileName, part, key, seriesName);
        }
        return new Entry(url, fileName, -1, "", "");
    }

    private static final Pattern MAGNET_DN = Pattern.compile("[?&]dn=([^&]+)");

    public static String fileNameOf(String url) {
        if (url.toLowerCase(Locale.ROOT).startsWith("magnet:")) {
            Matcher m = MAGNET_DN.matcher(url);
            if (m.find()) return percentDecode(m.group(1).replace('+', ' '));
            return "magnet link";
        }
        String path = url;
        int q = path.indexOf('?');
        if (q >= 0) path = path.substring(0, q);
        int hash = path.indexOf('#');
        if (hash >= 0) path = path.substring(0, hash);
        int slash = path.lastIndexOf('/');
        String name = slash >= 0 ? path.substring(slash + 1) : path;
        name = percentDecode(name);
        return name.isEmpty() ? url : name;
    }

    private static String directoryOf(String url) {
        String path = url;
        int q = path.indexOf('?');
        if (q >= 0) path = path.substring(0, q);
        int slash = path.lastIndexOf('/');
        return slash >= 0 ? path.substring(0, slash + 1) : "";
    }

    static String percentDecode(String s) {
        try { return URLDecoder.decode(s.replace("+", "%2B"), "UTF-8"); }
        catch (UnsupportedEncodingException | IllegalArgumentException e) { return s; }
    }

    /** Natural ordering helper (part2 before part10) for plain name lists. */
    public static int naturalCompare(String a, String b) {
        int i = 0, j = 0;
        int la = a.length(), lb = b.length();
        while (i < la && j < lb) {
            char ca = a.charAt(i), cb = b.charAt(j);
            if (ca >= '0' && ca <= '9' && cb >= '0' && cb <= '9') {
                int si = i, sj = j;
                while (i < la && a.charAt(i) >= '0' && a.charAt(i) <= '9') i++;
                while (j < lb && b.charAt(j) >= '0' && b.charAt(j) <= '9') j++;
                int zai = si, zbj = sj;
                while (zai < i - 1 && a.charAt(zai) == '0') zai++;
                while (zbj < j - 1 && b.charAt(zbj) == '0') zbj++;
                int lenA = i - zai, lenB = j - zbj;
                if (lenA != lenB) return lenA - lenB;
                for (int k = 0; k < lenA; k++) {
                    char da = a.charAt(zai + k), db = b.charAt(zbj + k);
                    if (da != db) return da - db;
                }
            } else {
                int cmp = Character.compare(
                        Character.toLowerCase(ca), Character.toLowerCase(cb));
                if (cmp != 0) return cmp;
                i++; j++;
            }
        }
        return (la - i) - (lb - j);
    }
}
