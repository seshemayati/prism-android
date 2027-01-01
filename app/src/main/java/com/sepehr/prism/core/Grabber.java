package com.sepehr.prism.core;

import java.io.*;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.regex.*;

/**
 * Site Grabber crawler mirroring upstream crates/prism-core/src/grabber.rs:
 * breadth-first from a start URL, depth limit (default 2), scope
 * sameHost(default)|sameDomain|subPath|any, extension filter (empty = any
 * non-HTML link), embedded media opt-in, files may live on other hosts,
 * maxPages 2000, concurrency 6, exclude substrings (logout/signout),
 * HEAD size fetching. Phase 2 additions: min/max size filters, custom
 * headers/cookies/login for the crawl. Credentials are only sent to the
 * start site's domain (upstream credentials_allowed rule, simplified).
 * Pure logic + injected Fetcher, so extraction/filter/crawl are JVM-tested
 * in-process.
 */
public final class Grabber {
    private Grabber() {}

    public static final class Config {
        public String startUrl = "";
        public int depth = 2;
        public String scope = "sameHost"; // sameHost|sameDomain|subPath|any
        public List<String> extensions = new ArrayList<>();
        public boolean includeEmbedded;
        public boolean filesAnyHost = true;
        public int maxPages = 2000;
        public int concurrency = 6;
        public List<String> exclude = new ArrayList<>(Arrays.asList("logout", "signout"));
        public boolean fetchSizes = true;
        public long minSize = 0;   // bytes, 0 = no minimum
        public long maxSize = 0;   // bytes, 0 = no maximum
        public String username = "", password = "";
        public String userAgent = "";
        public String cookies = "";
        public Map<String, String> headers = new LinkedHashMap<>();

        public Map<String, Object> toJson() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("startUrl", startUrl); m.put("depth", depth); m.put("scope", scope);
            m.put("extensions", new ArrayList<>(extensions));
            m.put("includeEmbedded", includeEmbedded);
            m.put("filesAnyHost", filesAnyHost);
            m.put("maxPages", maxPages); m.put("concurrency", concurrency);
            m.put("exclude", new ArrayList<>(exclude));
            m.put("fetchSizes", fetchSizes);
            m.put("minSize", minSize); m.put("maxSize", maxSize);
            m.put("username", username); // password/cookies never persisted
            m.put("userAgent", userAgent);
            return m;
        }
        public static Config fromJson(Map<String, Object> m) {
            Config c = new Config();
            if (m == null) return c;
            c.startUrl = Json.str(m, "startUrl", "");
            c.depth = (int) Json.num(m, "depth", 2);
            c.scope = Json.str(m, "scope", "sameHost");
            for (Object o : Json.list(m, "extensions")) c.extensions.add(String.valueOf(o));
            c.includeEmbedded = Json.bool(m, "includeEmbedded", false);
            c.filesAnyHost = Json.bool(m, "filesAnyHost", true);
            c.maxPages = (int) Json.num(m, "maxPages", 2000);
            c.concurrency = (int) Json.num(m, "concurrency", 6);
            c.exclude.clear();
            for (Object o : Json.list(m, "exclude")) c.exclude.add(String.valueOf(o));
            c.fetchSizes = Json.bool(m, "fetchSizes", true);
            c.minSize = Json.num(m, "minSize", 0);
            c.maxSize = Json.num(m, "maxSize", 0);
            c.username = Json.str(m, "username", "");
            c.userAgent = Json.str(m, "userAgent", "");
            return c;
        }
    }

    public static final class FoundFile {
        public String url, fileName, mime, referer;
        public long size = -1;
        public int depth;
        public Map<String, Object> toJson() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("url", url); m.put("fileName", fileName); m.put("size", size);
            m.put("mime", mime == null ? "" : mime);
            m.put("referer", referer == null ? "" : referer);
            m.put("depth", depth);
            return m;
        }
        public static FoundFile fromJson(Map<String, Object> m) {
            FoundFile f = new FoundFile();
            f.url = Json.str(m, "url", "");
            f.fileName = Json.str(m, "fileName", "");
            f.size = Json.num(m, "size", -1);
            f.mime = Json.str(m, "mime", "");
            f.referer = Json.str(m, "referer", "");
            f.depth = (int) Json.num(m, "depth", 0);
            return f;
        }
    }

    public interface Fetcher {
        /** GET a page; returns null on failure. Headers include auth/cookies
         *  only when credentialsAllowed for that URL. */
        Page get(String url, Map<String, String> headers);
        /** HEAD/probe a file: {size, mime} via Probe, null on failure. */
        Probe head(String url, Map<String, String> headers);
    }
    public static final class Page {
        public String finalUrl, html, contentType;
    }
    public static final class Probe {
        public long size = -1; public String mime;
    }
    public interface Listener {
        void onPage(String url, int depth, int pagesVisited, int queued);
        void onFile(FoundFile file);
        void onError(String url, String error);
        void onFinished(int pages, int files, boolean cancelled);
    }

    private static final Set<String> HTML_EXT = new HashSet<>(Arrays.asList(
            "html", "htm", "php", "asp", "aspx", "jsp", "shtml", "cgi", ""));

    // ----------------------------------------------------------- extraction
    private static final Pattern ATTR = Pattern.compile(
            "(?i)<(a|img|video|audio|source|link)\\b[^>]*?\\b(href|src|srcset)\\s*=\\s*(?:\"([^\"]*)\"|'([^']*)'|([^\\s>]+))");

    /** Returns {pageLinks, embeddedLinks} resolved against base, http(s) only,
     *  fragments stripped, de-duplicated in order. */
    public static List<List<String>> extractLinks(String base, String html) {
        List<String> links = new ArrayList<>(), embedded = new ArrayList<>();
        Set<String> seenL = new HashSet<>(), seenE = new HashSet<>();
        if (html == null) return Arrays.asList(links, embedded);
        Matcher m = ATTR.matcher(html);
        while (m.find()) {
            String tag = m.group(1).toLowerCase(Locale.ROOT);
            String attr = m.group(2).toLowerCase(Locale.ROOT);
            String val = m.group(3) != null ? m.group(3)
                    : m.group(4) != null ? m.group(4) : m.group(5);
            if (val == null) continue;
            List<String> candidates = new ArrayList<>();
            if (attr.equals("srcset")) {
                for (String part : val.split(",")) {
                    String u = part.trim().split("\\s+")[0];
                    if (!u.isEmpty()) candidates.add(u);
                }
            } else candidates.add(val.trim());
            boolean isEmbedded = !tag.equals("a");
            for (String cand : candidates) {
                String resolved = resolve(base, cand);
                if (resolved == null) continue;
                if (isEmbedded) { if (seenE.add(resolved)) embedded.add(resolved); }
                else if (seenL.add(resolved)) links.add(resolved);
            }
        }
        return Arrays.asList(links, embedded);
    }

    public static String resolve(String base, String href) {
        if (href == null) return null;
        String h = href.trim();
        if (h.isEmpty() || h.startsWith("#")) return null;
        String lower = h.toLowerCase(Locale.ROOT);
        if (lower.startsWith("javascript:") || lower.startsWith("mailto:")
                || lower.startsWith("tel:") || lower.startsWith("data:")
                || lower.startsWith("blob:")) return null;
        try {
            URL u = new URL(new URL(base), h);
            if (!u.getProtocol().equals("http") && !u.getProtocol().equals("https")) return null;
            String s = u.toString();
            int hash = s.indexOf('#');
            return hash >= 0 ? s.substring(0, hash) : s;
        } catch (Exception e) { return null; }
    }

    public static String extensionOf(String url) {
        try {
            String path = new URL(url).getPath();
            String last = path.substring(path.lastIndexOf('/') + 1);
            int dot = last.lastIndexOf('.');
            return dot > 0 ? last.substring(dot + 1).toLowerCase(Locale.ROOT) : "";
        } catch (Exception e) { return ""; }
    }

    public static String fileNameOf(String url) {
        try {
            String path = new URL(url).getPath();
            String last = path.substring(path.lastIndexOf('/') + 1);
            if (last.isEmpty()) return "download";
            return java.net.URLDecoder.decode(last, "UTF-8");
        } catch (Exception e) { return "download"; }
    }

    // --------------------------------------------------------------- scope
    public static boolean inScope(String scope, String startUrl, String candidate) {
        String a = ProxySpec.hostOf(startUrl), b = ProxySpec.hostOf(candidate);
        if (a == null || b == null) return false;
        if ("any".equals(scope)) return true;
        if ("sameDomain".equals(scope)) return sameDomain(a, b);
        if ("subPath".equals(scope)) {
            if (!a.equalsIgnoreCase(b)) return false;
            try {
                String sp = new URL(startUrl).getPath();
                String dir = sp.substring(0, sp.lastIndexOf('/') + 1);
                return new URL(candidate).getPath().startsWith(dir);
            } catch (Exception e) { return false; }
        }
        return a.equalsIgnoreCase(b); // sameHost
    }

    /** Registrable-domain approximation: last two labels (three for co.uk-like). */
    public static String registrableDomain(String host) {
        if (host == null) return "";
        String h = host.toLowerCase(Locale.ROOT);
        String[] parts = h.split("\\.");
        if (parts.length <= 2) return h;
        String second = parts[parts.length - 2];
        if (second.length() <= 3 && parts[parts.length - 1].length() == 2
                && parts.length >= 3)
            return parts[parts.length - 3] + "." + second + "." + parts[parts.length - 1];
        return second + "." + parts[parts.length - 1];
    }

    public static boolean sameDomain(String a, String b) {
        return registrableDomain(a).equals(registrableDomain(b));
    }

    /** Cookies/auth only to the start site's domain, never https->http. */
    public static boolean credentialsAllowed(String startUrl, String url) {
        try {
            URL s = new URL(startUrl), u = new URL(url);
            if (s.getProtocol().equals("https") && u.getProtocol().equals("http")) return false;
            return sameDomain(s.getHost(), u.getHost());
        } catch (Exception e) { return false; }
    }

    public static boolean isFileLink(Config cfg, String url) {
        String ext = extensionOf(url);
        if (!cfg.extensions.isEmpty()) {
            for (String e : cfg.extensions)
                if (e.trim().toLowerCase(Locale.ROOT).replace(".", "").equals(ext)) return true;
            return false;
        }
        return !HTML_EXT.contains(ext);
    }

    public static boolean excluded(Config cfg, String url) {
        String lower = url.toLowerCase(Locale.ROOT);
        for (String x : cfg.exclude)
            if (!x.isEmpty() && lower.contains(x.toLowerCase(Locale.ROOT))) return true;
        return false;
    }

    public static boolean sizeOk(Config cfg, long size) {
        if (size < 0) return cfg.minSize <= 0; // unknown size fails a minimum
        if (cfg.minSize > 0 && size < cfg.minSize) return false;
        return cfg.maxSize <= 0 || size <= cfg.maxSize;
    }

    // ---------------------------------------------------------------- crawl
    public static final class Crawler {
        private final Config cfg;
        private final Fetcher fetcher;
        private final Listener listener;
        private final AtomicBoolean cancelled = new AtomicBoolean();
        public Crawler(Config cfg, Fetcher fetcher, Listener listener) {
            this.cfg = cfg; this.fetcher = fetcher; this.listener = listener;
        }
        public void cancel() { cancelled.set(true); }
        public boolean isCancelled() { return cancelled.get(); }

        /** Blocking crawl; call on a background thread. Returns found files. */
        public List<FoundFile> run() {
            List<FoundFile> found = Collections.synchronizedList(new ArrayList<>());
            Set<String> visitedPages = ConcurrentHashMap.newKeySet();
            Set<String> seenFiles = ConcurrentHashMap.newKeySet();
            AtomicInteger pages = new AtomicInteger();
            // BFS by depth level, parallel within a level (upstream).
            List<String[]> level = new ArrayList<>(); // {url, referer}
            level.add(new String[]{cfg.startUrl, ""});
            visitedPages.add(cfg.startUrl);
            int depth = 0;
            ExecutorService pool = Executors.newFixedThreadPool(
                    Math.max(1, Math.min(32, cfg.concurrency)));
            try {
                while (!level.isEmpty() && depth <= cfg.depth && !cancelled.get()
                        && pages.get() < cfg.maxPages) {
                    List<String[]> next = Collections.synchronizedList(new ArrayList<>());
                    List<Future<?>> futures = new ArrayList<>();
                    final int levelDepth = depth;
                    for (String[] entry : level) {
                        if (pages.get() >= cfg.maxPages) break;
                        futures.add(pool.submit(() -> {
                            if (cancelled.get() || pages.incrementAndGet() > cfg.maxPages) return;
                            String url = entry[0];
                            Page page = fetcher.get(url, headersFor(url));
                            if (page == null || page.html == null) {
                                listener.onError(url, "could not fetch page");
                                return;
                            }
                            String base = page.finalUrl != null ? page.finalUrl : url;
                            listener.onPage(base, levelDepth, pages.get(), next.size());
                            List<List<String>> extracted = extractLinks(base, page.html);
                            for (String link : extracted.get(0)) {
                                if (cancelled.get() || excluded(cfg, link)) continue;
                                if (isFileLink(cfg, link)) {
                                    if (cfg.filesAnyHost || inScope(cfg.scope, cfg.startUrl, link))
                                        collect(found, seenFiles, link, base, levelDepth);
                                } else if (levelDepth < cfg.depth
                                        && inScope(cfg.scope, cfg.startUrl, link)
                                        && visitedPages.add(link)) {
                                    next.add(new String[]{link, base});
                                }
                            }
                            if (cfg.includeEmbedded) {
                                for (String link : extracted.get(1)) {
                                    if (cancelled.get() || excluded(cfg, link)) continue;
                                    if (cfg.filesAnyHost || inScope(cfg.scope, cfg.startUrl, link))
                                        collect(found, seenFiles, link, base, levelDepth);
                                }
                            }
                        }));
                    }
                    for (Future<?> f : futures) {
                        try { f.get(); } catch (Exception ignored) {}
                    }
                    level = new ArrayList<>(next);
                    depth++;
                }
            } finally {
                pool.shutdownNow();
            }
            listener.onFinished(Math.min(pages.get(), cfg.maxPages), found.size(), cancelled.get());
            return found;
        }

        private void collect(List<FoundFile> found, Set<String> seen,
                             String url, String referer, int depth) {
            if (!seen.add(url)) return;
            FoundFile f = new FoundFile();
            f.url = url; f.fileName = fileNameOf(url); f.referer = referer; f.depth = depth;
            if (cfg.fetchSizes || cfg.minSize > 0 || cfg.maxSize > 0) {
                Probe p = fetcher.head(url, headersFor(url));
                if (p != null) { f.size = p.size; f.mime = p.mime; }
            }
            if (!sizeOk(cfg, f.size)) return;
            found.add(f);
            listener.onFile(f);
        }

        private Map<String, String> headersFor(String url) {
            Map<String, String> h = new LinkedHashMap<>();
            boolean creds = credentialsAllowed(cfg.startUrl, url);
            for (Map.Entry<String, String> e : cfg.headers.entrySet()) {
                // Custom Authorization/Cookie headers are credentials too:
                // they must not ride to another domain / downgrade.
                if (!creds && ("authorization".equalsIgnoreCase(e.getKey())
                        || "cookie".equalsIgnoreCase(e.getKey()))) continue;
                h.put(e.getKey(), e.getValue());
            }
            if (!cfg.userAgent.isEmpty()) h.put("User-Agent", cfg.userAgent);
            if (creds) {
                if (!cfg.cookies.isEmpty()) h.put("Cookie", cfg.cookies);
                if (!cfg.username.isEmpty())
                    h.put("Authorization", Auth.basic(cfg.username, cfg.password));
            }
            return h;
        }
    }

    /** Reads a page body as text with a size cap (2 MiB) for the Android fetcher. */
    public static String readText(InputStream in, String charset) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[16384];
        int n;
        while ((n = in.read(buf)) >= 0) {
            if (n == 0) continue;
            out.write(buf, 0, n);
            if (out.size() > 2 * 1024 * 1024) break;
        }
        String cs = charset == null || charset.isEmpty() ? "UTF-8" : charset;
        try { return new String(out.toByteArray(), cs); }
        catch (Exception e) { return new String(out.toByteArray(), StandardCharsets.UTF_8); }
    }
}
