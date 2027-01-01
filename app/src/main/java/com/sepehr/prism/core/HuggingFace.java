package com.sepehr.prism.core;

import java.io.UnsupportedEncodingException;
import java.net.URL;
import java.net.URLEncoder;
import java.util.*;
import java.util.regex.*;

/**
 * Hugging Face models/datasets, ported from upstream
 * crates/prism-core/src/huggingface.rs (Phase 5): a repository is found by
 * name ({@code owner/name}), link or search; its files are listed with sizes
 * and SHA-256 (Git LFS oid); Prism suggests the files worth downloading
 * (one GGUF quantization, or the weights in one format); chosen files become
 * ordinary multi-connection downloads in the "Hugging Face" queue, checked
 * against their SHA-256 when they finish.
 *
 * Pure logic (no Android, no sockets) so it is JVM-testable in-process.
 * The access token is never stored with a download: {@link #shouldAuthorize}
 * decides at request-build time whether a resolve link on the configured
 * server gets the token, and the engine strips Authorization/Cookie when a
 * redirect leaves the host, so the token never reaches the download CDN.
 */
public final class HuggingFace {
    private HuggingFace() {}

    public static final String DEFAULT_ENDPOINT = "https://huggingface.co";
    public static final String MIRROR_ENDPOINT = "https://hf-mirror.com";
    /** Queue model files go into (created when first needed), upstream name. */
    public static final String QUEUE_NAME = "Hugging Face";
    /** Files up to this size go first: configs/tokenizers before weights. */
    public static final long SMALL_FILE = 64L << 20;

    public enum Kind {
        MODEL("models", ""), DATASET("datasets", "datasets/");
        public final String api, urlPrefix;
        Kind(String api, String urlPrefix) { this.api = api; this.urlPrefix = urlPrefix; }
    }

    /** A repository the user named. */
    public static final class RepoRef {
        public Kind kind = Kind.MODEL;
        public String id;              // owner/name
        public String revision;        // null = main
        public String path;            // folder/file the link pointed at, or null
    }

    /** What a Hugging Face input names. */
    public static final class Link {
        public RepoRef repo;           // repository page/folder: open model window
        public String filePageUrl;     // /blob/ page rewritten to /resolve/
        public boolean isRepo() { return repo != null; }
    }

    public static final class RepoFile {
        public String path;
        public long size;
        public String sha256;          // LFS oid, null for plain git files
        public RepoFile() {}
        public RepoFile(String path, long size, String sha256) {
            this.path = path; this.size = size; this.sha256 = sha256;
        }
    }

    /** One GGUF version (a quantization, maybe split into parts). */
    public static final class Variant {
        public String label;
        public List<String> files = new ArrayList<>();
        public long size;
    }

    public static final class Suggestion {
        public List<Variant> variants = new ArrayList<>(); // empty when only one
        public String variant;                             // picked by default
        public List<String> extras = new ArrayList<>();    // mmproj vision part
        public List<String> files = new ArrayList<>();     // suggested files
    }

    public static final class Repo {
        public Kind kind = Kind.MODEL;
        public String id, sha, revision, pageUrl, path;
        public boolean gated, isPrivate, gguf;
        public Long downloads, likes;
        public String pipelineTag, library;
        public List<RepoFile> files = new ArrayList<>();
        public Suggestion suggestion = new Suggestion();
    }

    public static final class Hit {
        public String id, pipelineTag;
        public Long downloads, likes;
        public boolean gguf, gated;
    }

    /** Why a repository could not be read (upstream Problem codes). */
    public enum Problem {
        NOT_FOUND("hf:notFound"), NEEDS_TOKEN("hf:needsToken"),
        BAD_TOKEN("hf:badToken"), GATED("hf:gated"),
        RATE_LIMITED("hf:rateLimited"), SERVER("hf:server"),
        NETWORK("hf:network");
        public final String code;
        Problem(String code) { this.code = code; }

        public static Problem fromStatus(int status, String errorCode,
                                         boolean hasToken) {
            // Without a token, private, gated and typo all answer 401.
            if (status == 401 && !hasToken) return NEEDS_TOKEN;
            if ("GatedRepo".equals(errorCode) || status == 403) return GATED;
            if (status == 401) return BAD_TOKEN;
            if (status == 404 || "RepoNotFound".equals(errorCode)
                    || "RevisionNotFound".equals(errorCode)
                    || "EntryNotFound".equals(errorCode)) return NOT_FOUND;
            if (status == 429) return RATE_LIMITED;
            return SERVER;
        }

        public static Problem fromCode(String code) {
            for (Problem p : values()) if (p.code.equals(code)) return p;
            return SERVER;
        }
    }

    // ------------------------------------------------------------- parsing
    /** First path segments on the site that are not owners (upstream list). */
    private static final Set<String> RESERVED = new HashSet<>(Arrays.asList(
            "api", "docs", "spaces", "models", "settings", "blog", "pricing",
            "organizations", "collections", "papers", "learn", "join", "login",
            "logout", "posts", "chat", "enterprise", "tasks", "search", "new",
            "new-dataset", "new-space", "new-collection", "notifications",
            "inference-endpoints", "welcome", "terms-of-service", "privacy",
            "changelog", "hub", "oauth", "billing", "storage", "subscribe",
            "status", "upload", "inference", "mcp", "deploy"));

    static boolean validPart(String s) {
        if (s == null || s.isEmpty() || s.length() > 96) return false;
        if (s.startsWith(".") || s.startsWith("-") || s.contains("..")) return false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (!Character.isLetterOrDigit(c) && c != '-' && c != '_' && c != '.')
                return false;
            if (c > 127) return false;
        }
        return true;
    }

    private static String hostOf(String endpoint) {
        try {
            String h = new URL(endpoint).getHost();
            return h == null ? null : h.toLowerCase(Locale.ROOT);
        } catch (Exception e) { return null; }
    }

    private static boolean isHubHost(String host, String endpoint) {
        if (host == null) return false;
        String h = host.toLowerCase(Locale.ROOT);
        if (h.startsWith("www.")) h = h.substring(4);
        if (h.equals("huggingface.co") || h.equals("hf.co")
                || h.equals("hf-mirror.com")) return true;
        String eh = hostOf(endpoint);
        if (eh != null && eh.startsWith("www.")) eh = eh.substring(4);
        return h.equals(eh);
    }

    /**
     * What {@code input} names: {@code owner/name},
     * {@code datasets/owner/name}, or a link to a repository, a folder in it
     * or a file's page. Null for anything else (a file's own /resolve/ link
     * included: it downloads like any other link).
     */
    public static Link parse(String input, String endpoint) {
        if (input == null) return null;
        String in = input.trim();
        if (in.contains("://")) return parseUrl(in, endpoint);
        String trimmed = in.replaceAll("^/+", "").replaceAll("/+$", "");
        if (trimmed.isEmpty()) return null;
        String[] parts = trimmed.split("/");
        Kind kind = Kind.MODEL;
        int off = 0;
        if (parts.length > 0 && parts[0].equals("datasets")) {
            kind = Kind.DATASET; off = 1;
        }
        if (parts.length - off != 2) return null;
        String owner = parts[off], name = parts[off + 1];
        if (!validPart(owner) || !validPart(name) || RESERVED.contains(owner))
            return null;
        Link link = new Link();
        link.repo = new RepoRef();
        link.repo.kind = kind;
        link.repo.id = owner + "/" + name;
        return link;
    }

    private static Link parseUrl(String input, String endpoint) {
        URL url;
        try { url = new URL(input); } catch (Exception e) { return null; }
        if (!url.getProtocol().equals("http") && !url.getProtocol().equals("https"))
            return null;
        if (!isHubHost(url.getHost(), endpoint)) return null;
        List<String> segments = new ArrayList<>();
        for (String s : url.getPath().split("/"))
            if (!s.isEmpty()) segments.add(percentDecode(s));
        Kind kind = Kind.MODEL;
        int off = 0;
        if (!segments.isEmpty() && segments.get(0).equals("datasets")) {
            kind = Kind.DATASET; off = 1;
        }
        if (segments.size() - off < 2) return null;
        String owner = segments.get(off), name = segments.get(off + 1);
        if (!validPart(owner) || !validPart(name) || RESERVED.contains(owner))
            return null;
        List<String> tail = segments.subList(off + 2, segments.size());
        Link link = new Link();
        if (tail.size() >= 3 && tail.get(0).equals("blob")) {
            // File page: the file itself is at the /resolve/ link.
            String path = url.getPath();
            int i = path.indexOf("/blob/");
            if (i < 0) return null;
            StringBuilder b = new StringBuilder();
            b.append(url.getProtocol()).append("://").append(url.getHost());
            if (url.getPort() > 0) b.append(':').append(url.getPort());
            b.append(path.substring(0, i)).append("/resolve/")
             .append(path.substring(i + 6));
            link.filePageUrl = b.toString();
            return link;
        }
        if (!tail.isEmpty() && tail.get(0).equals("resolve")) return null;
        link.repo = new RepoRef();
        link.repo.kind = kind;
        link.repo.id = owner + "/" + name;
        if (tail.size() >= 2 && tail.get(0).equals("tree")) {
            link.repo.revision = tail.get(1);
            if (tail.size() > 2)
                link.repo.path = join(tail.subList(2, tail.size()), "/");
        }
        return link;
    }

    /** A name/link that should open straight away instead of searching
     *  (upstream ModelWindow looksLikeRepo). */
    public static boolean looksLikeRepo(String q) {
        if (q == null) return false;
        String s = q.trim();
        return s.matches("(?i)^(https?://.*|(datasets/)?[\\w.-]+/[\\w.-]+)$");
    }

    // ------------------------------------------------------------ endpoint
    /** The server: the setting when it is a valid URL, else huggingface.co
     *  (no trailing slash). Android has no HF_ENDPOINT env; the mirror
     *  preset/custom address in Settings covers the same need. */
    public static String endpoint(String setting) {
        String v = setting == null ? "" : setting.trim();
        while (v.endsWith("/")) v = v.substring(0, v.length() - 1);
        try {
            URL u = new URL(v);
            if ((u.getProtocol().equals("http") || u.getProtocol().equals("https"))
                    && u.getHost() != null && !u.getHost().isEmpty())
                return v;
        } catch (Exception ignored) {}
        return DEFAULT_ENDPOINT;
    }

    /** Clean a typed token; null when unusable (upstream token()). */
    public static String cleanToken(String v) {
        if (v == null) return null;
        String t = v.trim();
        if (t.isEmpty()) return null;
        for (int i = 0; i < t.length(); i++)
            if (Character.isWhitespace(t.charAt(i))) return null;
        return t;
    }

    /**
     * Whether the access token may be added to this download request:
     * only a /resolve/ link on the configured server itself (or, with the
     * default server, huggingface.co/www/hf.co over https). Mirrors
     * upstream authorize(); the engine additionally strips the header when
     * a redirect crosses to the CDN host.
     */
    public static boolean shouldAuthorize(String url, String endpointSetting) {
        String server = endpoint(endpointSetting);
        URL u, e;
        try { u = new URL(url); e = new URL(server); }
        catch (Exception ex) { return false; }
        if (u.getPath() == null || !u.getPath().contains("/resolve/")) return false;
        if (sameOrigin(u, e)) return true;
        if (server.equals(DEFAULT_ENDPOINT) && u.getProtocol().equals("https")
                && u.getPort() < 0) {
            String h = u.getHost().toLowerCase(Locale.ROOT);
            return h.equals("huggingface.co") || h.equals("www.huggingface.co")
                    || h.equals("hf.co");
        }
        return false;
    }

    private static boolean sameOrigin(URL a, URL b) {
        int pa = a.getPort() >= 0 ? a.getPort() : a.getDefaultPort();
        int pb = b.getPort() >= 0 ? b.getPort() : b.getDefaultPort();
        return a.getProtocol().equalsIgnoreCase(b.getProtocol())
                && a.getHost().equalsIgnoreCase(b.getHost()) && pa == pb;
    }

    // ---------------------------------------------------------------- URLs
    /** Percent-encode one path segment (upstream SEGMENT set). */
    public static String encodeSegment(String s) {
        StringBuilder b = new StringBuilder();
        try {
            for (byte by : s.getBytes("UTF-8")) {
                int c = by & 0xff;
                boolean keep = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')
                        || (c >= '0' && c <= '9')
                        || "!$&'()*+,;=:@-._~".indexOf(c) >= 0;
                if (keep) b.append((char) c);
                else b.append(String.format(Locale.ROOT, "%%%02X", c));
            }
        } catch (UnsupportedEncodingException e) { return s; }
        return b.toString();
    }

    public static String percentDecode(String s) {
        try {
            StringBuilder b = new StringBuilder();
            java.io.ByteArrayOutputStream bytes = new java.io.ByteArrayOutputStream();
            for (int i = 0; i < s.length(); i++) {
                char c = s.charAt(i);
                if (c == '%' && i + 2 < s.length()) {
                    try {
                        bytes.write(Integer.parseInt(s.substring(i + 1, i + 3), 16));
                        i += 2;
                        continue;
                    } catch (NumberFormatException ignored) {}
                }
                if (bytes.size() > 0) {
                    b.append(new String(bytes.toByteArray(), "UTF-8"));
                    bytes.reset();
                }
                b.append(c);
            }
            if (bytes.size() > 0) b.append(new String(bytes.toByteArray(), "UTF-8"));
            return b.toString();
        } catch (Exception e) { return s; }
    }

    private static String encodeQuery(String s) {
        try { return URLEncoder.encode(s, "UTF-8"); }
        catch (UnsupportedEncodingException e) { return s; }
    }

    /** A file's download link, pinned to a commit (upstream file_url). */
    public static String fileUrl(String endpoint, Kind kind, String id,
                                 String revision, String path) {
        StringBuilder p = new StringBuilder();
        String[] parts = path.split("/");
        for (int i = 0; i < parts.length; i++) {
            if (i > 0) p.append('/');
            p.append(encodeSegment(parts[i]));
        }
        String base = endpoint == null ? DEFAULT_ENDPOINT : endpoint;
        while (base.endsWith("/")) base = base.substring(0, base.length() - 1);
        return base + "/" + kind.urlPrefix + id + "/resolve/"
                + encodeSegment(revision) + "/" + p;
    }

    /** Search URL: upstream sorts trending for "", downloads for a query;
     *  {@code sort} may override with downloads|trendingScore|likes. */
    public static String searchUrl(String endpoint, String query, String sort) {
        String q = query == null ? "" : query.trim();
        String s = sort;
        if (s == null || s.isEmpty())
            s = q.isEmpty() ? "trendingScore" : "downloads";
        StringBuilder b = new StringBuilder(endpoint(endpoint));
        b.append("/api/models?sort=").append(s).append("&direction=-1&limit=12");
        if (!q.isEmpty()) b.append("&search=").append(encodeQuery(q));
        return b.toString();
    }

    public static String repoApiUrl(String endpoint, RepoRef ref) {
        String revision = ref.revision == null ? "main" : ref.revision;
        return endpoint(endpoint) + "/api/" + ref.kind.api + "/" + ref.id
                + "/revision/" + encodeSegment(revision) + "?blobs=true";
    }

    /** Recursive tree listing (sizes + LFS oid) for repos whose siblings
     *  carry no sizes. */
    public static String treeApiUrl(String endpoint, RepoRef ref) {
        String revision = ref.revision == null ? "main" : ref.revision;
        return endpoint(endpoint) + "/api/" + ref.kind.api + "/" + ref.id
                + "/tree/" + encodeSegment(revision) + "?recursive=true";
    }

    public static String pageUrl(String endpoint, Kind kind, String id) {
        return endpoint(endpoint) + "/" + kind.urlPrefix + id;
    }

    // --------------------------------------------------------- API parsing
    private static boolean isGated(Object v) {
        return v != null && !Boolean.FALSE.equals(v);
    }

    private static Long optLong(Map<String, Object> m, String key) {
        Object v = m.get(key);
        return v instanceof Number ? ((Number) v).longValue() : null;
    }

    private static boolean validSha(String h) {
        if (h == null || h.length() != 64) return false;
        for (int i = 0; i < h.length(); i++) {
            char c = h.charAt(i);
            if (!((c >= '0' && c <= '9') || (c >= 'a' && c <= 'f')
                    || (c >= 'A' && c <= 'F'))) return false;
        }
        return true;
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> objList(Object v) {
        List<Map<String, Object>> out = new ArrayList<>();
        if (v instanceof List)
            for (Object o : (List<Object>) v)
                if (o instanceof Map) out.add((Map<String, Object>) o);
        return out;
    }

    private static List<String> strList(Object v) {
        List<String> out = new ArrayList<>();
        if (v instanceof List)
            for (Object o : (List<?>) v)
                if (o instanceof String) out.add((String) o);
        return out;
    }

    /** Parse /api/models search answer. */
    public static List<Hit> parseSearch(String json) {
        List<Hit> out = new ArrayList<>();
        Object v = Json.parse(json);
        if (!(v instanceof List)) return out;
        for (Map<String, Object> m : objList(v)) {
            String id = Json.str(m, "id", "");
            if (!id.contains("/")) continue;
            Hit h = new Hit();
            h.id = id;
            h.downloads = optLong(m, "downloads");
            h.likes = optLong(m, "likes");
            h.pipelineTag = Json.str(m, "pipeline_tag", null);
            h.gguf = strList(m.get("tags")).contains("gguf");
            h.gated = isGated(m.get("gated"));
            out.add(h);
        }
        return out;
    }

    /** Parse /api/{models|datasets}/{id}/revision/{rev}?blobs=true. */
    public static Repo parseRepo(String json, RepoRef ref, String endpoint) {
        Map<String, Object> m = Json.parseObject(json);
        Repo r = new Repo();
        r.kind = ref.kind;
        r.revision = ref.revision == null ? "main" : ref.revision;
        r.path = ref.path;
        String id = Json.str(m, "id", "");
        r.id = id.isEmpty() ? ref.id : id;
        String sha = Json.str(m, "sha", "");
        r.sha = sha.isEmpty() ? r.revision : sha;
        r.gated = isGated(m.get("gated"));
        r.isPrivate = Json.bool(m, "private", false);
        r.downloads = optLong(m, "downloads");
        r.likes = optLong(m, "likes");
        r.pipelineTag = Json.str(m, "pipeline_tag", null);
        r.library = Json.str(m, "library_name", null);
        for (Map<String, Object> s : objList(m.get("siblings"))) {
            String name = Json.str(s, "rfilename", "");
            if (name.isEmpty()) continue;
            Map<String, Object> lfs = Json.obj(s.get("lfs"));
            long size = Json.num(s, "size", -1);
            String sha256 = null;
            if (lfs != null) {
                if (size < 0) size = Json.num(lfs, "size", 0);
                String h = Json.str(lfs, "sha256", null);
                if (validSha(h)) sha256 = h.toLowerCase(Locale.ROOT);
            }
            r.files.add(new RepoFile(name, Math.max(0, size), sha256));
        }
        r.gguf = strList(m.get("tags")).contains("gguf");
        if (!r.gguf)
            for (RepoFile f : r.files)
                if (lowerExt(f.path).equals("gguf")) { r.gguf = true; break; }
        r.pageUrl = pageUrl(endpoint, r.kind, r.id);
        r.suggestion = suggest(r.files, r.kind, r.path);
        return r;
    }

    /** Parse /tree/{rev}?recursive=true entries into files. */
    public static List<RepoFile> parseTree(String json) {
        List<RepoFile> out = new ArrayList<>();
        Object v = Json.parse(json);
        if (!(v instanceof List)) return out;
        for (Map<String, Object> e : objList(v)) {
            if (!"file".equals(Json.str(e, "type", "file"))) continue;
            String path = Json.str(e, "path", "");
            if (path.isEmpty()) continue;
            long size = Json.num(e, "size", 0);
            String sha256 = null;
            Map<String, Object> lfs = Json.obj(e.get("lfs"));
            if (lfs != null) {
                String oid = Json.str(lfs, "oid", null);
                if (validSha(oid)) sha256 = oid.toLowerCase(Locale.ROOT);
                long ls = Json.num(lfs, "size", 0);
                if (size <= 0 && ls > 0) size = ls;
            }
            out.add(new RepoFile(path, Math.max(0, size), sha256));
        }
        return out;
    }

    /** Fill missing sizes/hashes from the tree listing; tree-only files are
     *  appended. Returns true when anything changed. */
    public static boolean mergeTree(Repo repo, List<RepoFile> tree) {
        Map<String, RepoFile> byPath = new HashMap<>();
        for (RepoFile f : repo.files) byPath.put(f.path, f);
        boolean changed = false;
        for (RepoFile t : tree) {
            RepoFile f = byPath.get(t.path);
            if (f == null) {
                repo.files.add(t);
                byPath.put(t.path, t);
                changed = true;
            } else {
                if (f.size <= 0 && t.size > 0) { f.size = t.size; changed = true; }
                if (f.sha256 == null && t.sha256 != null) {
                    f.sha256 = t.sha256; changed = true;
                }
            }
        }
        if (changed) repo.suggestion = suggest(repo.files, repo.kind, repo.path);
        return changed;
    }

    /** True when siblings lack sizes/hashes worth a tree fetch. */
    public static boolean needsTree(Repo repo) {
        if (repo.files.isEmpty()) return true;
        for (RepoFile f : repo.files)
            if (f.size <= 0 && !f.path.equals(".gitattributes")) return true;
        return false;
    }

    // -------------------------------------------------------- file picking
    private static final Pattern QUANT = Pattern.compile(
            "(?i)(?:^|[-_.\\s])((?:UD-)?(?:I?Q[1-8](?:_[0-9A-Z]{1,4}){0,3}"
            + "|TQ[12]_0|MXFP4(?:_MOE)?|BF16|FP16|F16|FP32|F32|FP8"
            + "|F8(?:_E4M3)?))(?:$|[-_.\\s])");
    private static final Pattern SPLIT_PART =
            Pattern.compile("(?i)-\\d{5}-of-\\d{5}$");

    public static String fileName(String path) {
        int i = path.lastIndexOf('/');
        return i >= 0 ? path.substring(i + 1) : path;
    }

    public static String lowerExt(String path) {
        String name = fileName(path);
        int i = name.lastIndexOf('.');
        return i >= 0 ? name.substring(i + 1).toLowerCase(Locale.ROOT) : "";
    }

    /** A GGUF file's quantization ("Q4_K_M"), from its name or its folder. */
    public static String quantOf(String path) {
        String stem = fileName(path);
        if (stem.endsWith(".gguf") || stem.endsWith(".GGUF"))
            stem = stem.substring(0, stem.length() - 5);
        stem = SPLIT_PART.matcher(stem).replaceAll("");
        String q = lastQuant(stem);
        if (q != null) return q;
        int slash = path.lastIndexOf('/');
        if (slash > 0) return lastQuant(fileName(path.substring(0, slash)));
        return null;
    }

    private static String lastQuant(String s) {
        Matcher m = QUANT.matcher(s);
        String found = null;
        while (m.find()) found = m.group(1).toUpperCase(Locale.ROOT);
        return found;
    }

    private static boolean isMmproj(String path) {
        return fileName(path).toLowerCase(Locale.ROOT).contains("mmproj");
    }

    /** Usual balance of size and quality first (upstream PREFERRED). */
    private static final String[] PREFERRED = {
            "Q4_K_M", "UD-Q4_K_XL", "Q4_K_XL", "Q4_K_S", "IQ4_XS", "IQ4_NL",
            "Q4_0", "MXFP4", "MXFP4_MOE", "Q5_K_M", "UD-Q5_K_XL", "Q5_K_S",
            "Q6_K", "UD-Q6_K_XL", "Q8_0", "UD-Q8_K_XL"};

    private static final Set<String> ALT_DIRS = new HashSet<>(Arrays.asList(
            "onnx", "openvino", "coreml", "tflite", "mlx", "original", "tensorrt"));
    private static final Set<String> ALT_EXTS = new HashSet<>(Arrays.asList(
            "h5", "msgpack", "ot", "onnx", "onnx_data", "tflite", "mlmodel", "pb"));

    /** Folders/formats that repeat the main weights in another form. */
    private static boolean isAlternativeFormat(String path) {
        String lower = path.toLowerCase(Locale.ROOT);
        int slash = lower.indexOf('/');
        String top = slash >= 0 ? lower.substring(0, slash) : lower;
        if (ALT_DIRS.contains(top)) return true;
        if (ALT_EXTS.contains(lowerExt(lower))) return true;
        return lower.endsWith("/model.mlpackage");
    }

    /** The files Prism suggests ({@code path}: folder/file a link pointed at). */
    public static Suggestion suggest(List<RepoFile> files, Kind kind, String path) {
        if (path != null) {
            String p = path.replaceAll("^/+", "").replaceAll("/+$", "");
            if (!p.isEmpty()) {
                List<String> inside = new ArrayList<>();
                for (RepoFile f : files)
                    if (f.path.equals(p) || f.path.startsWith(p + "/"))
                        inside.add(f.path);
                if (!inside.isEmpty()) {
                    Suggestion s = suggestAll(files, kind);
                    s.files = inside;
                    s.variant = null;
                    return s;
                }
            }
        }
        return suggestAll(files, kind);
    }

    private static Suggestion suggestAll(List<RepoFile> files, Kind kind) {
        Suggestion s = new Suggestion();
        if (kind == Kind.DATASET) {
            for (RepoFile f : files)
                if (!f.path.equals(".gitattributes")) s.files.add(f.path);
            return s;
        }
        List<RepoFile> gguf = new ArrayList<>();
        boolean weightsElsewhere = false;
        for (RepoFile f : files) {
            String ext = lowerExt(f.path);
            if (ext.equals("gguf")) gguf.add(f);
            if ((ext.equals("safetensors") || ext.equals("bin")
                    || ext.equals("pt") || ext.equals("pth"))
                    && f.size > SMALL_FILE) weightsElsewhere = true;
        }
        if (!gguf.isEmpty() && !weightsElsewhere) return suggestGguf(gguf);
        s.files = suggestWeights(files);
        return s;
    }

    private static Suggestion suggestGguf(List<RepoFile> gguf) {
        Map<String, List<RepoFile>> groups = new TreeMap<>();
        List<RepoFile> extras = new ArrayList<>();
        for (RepoFile f : gguf) {
            if (isMmproj(f.path)) { extras.add(f); continue; }
            String label = quantOf(f.path);
            if (label == null) {
                String stem = fileName(f.path);
                if (stem.endsWith(".gguf"))
                    stem = stem.substring(0, stem.length() - 5);
                label = SPLIT_PART.matcher(stem).replaceAll("");
            }
            List<RepoFile> g = groups.get(label);
            if (g == null) { g = new ArrayList<>(); groups.put(label, g); }
            g.add(f);
        }
        List<Variant> variants = new ArrayList<>();
        for (Map.Entry<String, List<RepoFile>> e : groups.entrySet()) {
            List<RepoFile> fs = e.getValue();
            Collections.sort(fs, new Comparator<RepoFile>() {
                @Override public int compare(RepoFile a, RepoFile b) {
                    return a.path.compareTo(b.path);
                }
            });
            Variant v = new Variant();
            v.label = e.getKey();
            for (RepoFile f : fs) { v.files.add(f.path); v.size += f.size; }
            variants.add(v);
        }
        Collections.sort(variants, new Comparator<Variant>() {
            @Override public int compare(Variant a, Variant b) {
                int c = Long.compare(a.size, b.size);
                return c != 0 ? c : a.label.compareTo(b.label);
            }
        });
        Variant picked = null;
        for (String p : PREFERRED) {
            for (Variant v : variants)
                if (v.label.equals(p)) { picked = v; break; }
            if (picked != null) break;
        }
        if (picked == null && !variants.isEmpty())
            picked = variants.get(Math.max(0, variants.size() - 1) / 2);
        // One vision part is enough: 16-bit if there is one.
        RepoFile extra = null;
        for (RepoFile f : extras) {
            if (extra == null || mmprojRank(f) < mmprojRank(extra)
                    || (mmprojRank(f) == mmprojRank(extra)
                        && f.path.compareTo(extra.path) < 0))
                extra = f;
        }
        Suggestion s = new Suggestion();
        if (picked != null) {
            s.variant = picked.label;
            s.files.addAll(picked.files);
        }
        if (extra != null) {
            s.extras.add(extra.path);
            s.files.add(extra.path);
        }
        if (variants.size() > 1) s.variants = variants;
        return s;
    }

    private static int mmprojRank(RepoFile f) {
        String q = quantOf(f.path);
        if ("F16".equals(q) || "FP16".equals(q)) return 0;
        if ("BF16".equals(q)) return 1;
        if ("Q8_0".equals(q)) return 2;
        if ("F32".equals(q) || "FP32".equals(q)) return 4;
        return 3;
    }

    /**
     * Everything needed to load the model, in one weights format:
     * safetensors when there are any (not also the PyTorch .bin, ONNX,
     * TensorFlow or the original/ checkpoint), and of an x.safetensors
     * with an x.fp16.safetensors beside it, only the first. Config and
     * tokenizer essentials ride along because they are not alternative
     * formats. (Upstream suggest_weights, verbatim logic.)
     */
    private static List<String> suggestWeights(List<RepoFile> files) {
        boolean safetensors = false;
        Set<String> names = new HashSet<>();
        for (RepoFile f : files) {
            names.add(f.path);
            if (lowerExt(f.path).equals("safetensors")) safetensors = true;
        }
        List<String> out = new ArrayList<>();
        for (RepoFile f : files) {
            if (f.path.equals(".gitattributes")) continue;
            if (isAlternativeFormat(f.path)) continue;
            String ext = lowerExt(f.path);
            if (ext.equals("gguf")) continue;
            if (safetensors && (ext.equals("bin") || ext.equals("pt")
                    || ext.equals("pth") || ext.equals("ckpt"))) {
                // Small .bin files that aren't weights stay.
                if (!(f.size <= SMALL_FILE
                        && !fileName(f.path).startsWith("pytorch_model")))
                    continue;
            }
            // unet/model.fp16.safetensors next to unet/model.safetensors.
            boolean dup = false;
            int dot = f.path.lastIndexOf('.');
            if (dot > 0) {
                String stem = f.path.substring(0, dot);
                String e = f.path.substring(dot + 1);
                for (String v : new String[]{"fp16", "fp32", "bf16"})
                    if (stem.endsWith("." + v)
                            && names.contains(stem.substring(
                                    0, stem.length() - v.length() - 1) + "." + e))
                        dup = true;
            }
            if (dup) continue;
            out.add(f.path);
        }
        return out;
    }

    /** Small files first, then by path (split parts in order). */
    public static void downloadOrder(List<RepoFile> files) {
        Collections.sort(files, new Comparator<RepoFile>() {
            @Override public int compare(RepoFile a, RepoFile b) {
                boolean ab = a.size > SMALL_FILE, bb = b.size > SMALL_FILE;
                if (ab != bb) return ab ? 1 : -1;
                return a.path.compareTo(b.path);
            }
        });
    }

    /**
     * A repository file's place under the model folder as a relative path,
     * or null for paths that would leave it (upstream local_path, with
     * Android-safe component sanitizing instead of desktop sanitize_name).
     */
    public static String localRelative(String path) {
        if (path == null) return null;
        StringBuilder out = new StringBuilder();
        for (String part : path.split("/")) {
            if (part.isEmpty() || part.equals(".") || part.equals("..")
                    || part.contains("\\") || part.contains(":"))
                return null;
            if (out.length() > 0) out.append('/');
            out.append(sanitizeComponent(part));
        }
        return out.length() == 0 ? null : out.toString();
    }

    public static String sanitizeComponent(String name) {
        String cleaned = name.replaceAll("[\\\\/:*?\"<>|\\x00-\\x1f]", "_").trim();
        if (cleaned.isEmpty() || cleaned.equals(".") || cleaned.equals(".."))
            return "download";
        return cleaned;
    }

    /** Default save subfolder under Download/Prism (upstream models folder
     *  is {@code Models} in the download folder, then owner/name). */
    public static String modelSubdir(Kind kind, String id) {
        StringBuilder b = new StringBuilder("Models");
        if (kind == Kind.DATASET) b.append("/datasets");
        for (String part : id.split("/"))
            b.append('/').append(sanitizeComponent(part));
        return b.toString();
    }

    /** Subfolder inside a user-picked models folder (LM Studio layout:
     *  owner/name directly below it). */
    public static String modelSubdirInFolder(Kind kind, String id) {
        StringBuilder b = new StringBuilder();
        if (kind == Kind.DATASET) b.append("datasets");
        for (String part : id.split("/")) {
            if (b.length() > 0) b.append('/');
            b.append(sanitizeComponent(part));
        }
        return b.toString();
    }

    private static String join(List<String> parts, String sep) {
        StringBuilder b = new StringBuilder();
        for (String p : parts) {
            if (b.length() > 0) b.append(sep);
            b.append(p);
        }
        return b.toString();
    }
}
