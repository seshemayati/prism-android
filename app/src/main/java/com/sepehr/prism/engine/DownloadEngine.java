package com.sepehr.prism.engine;

import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import com.sepehr.prism.core.Auth;
import com.sepehr.prism.core.ProxySpec;

/**
 * Multi-connection HTTP/HTTPS download engine: a Java port of upstream
 * prism-engine behaviour (FortoGraphy/prism-download-manager, MIT).
 * Probe with Range, dynamic segmentation with work stealing, per-host
 * connection-limit learning, exponential backoff retries, If-Range resume
 * validation, hierarchical token-bucket speed limits, positioned writes.
 * Android-independent so it is unit-testable on the JVM.
 */
public final class DownloadEngine implements Runner {

    public static final class Request {
        public String url;
        public int connections = 8;              // upstream default_connections
        public int maxRetries = 20;              // upstream max_retries
        public String username, password;        // HTTP auth (Add URL dialog)
        public String authMode = "auto";         // auto|basic|digest|ntlm
        public String domain = "";               // NTLM domain (or DOMAIN\\user)
        public String userAgent = "Prism/0.3.0 (Android)";
        public String referer, cookies;          // per-download, may be null
        public Map<String, String> headers = new LinkedHashMap<>(); // custom headers
        public ProxySpec proxy;                  // null = system routing
        public List<String> mirrors = new ArrayList<>(); // extra URLs, same file
        public long speedLimit = 0;              // per-download, 0 = unlimited
        public List<RateLimiter> extraLimiters = new ArrayList<>(); // queue + global
        public ResumeState resume;               // null = fresh
        public Transport transport;              // null = HttpURLConnection
    }

    /** Persisted crash-safe state (SQLite on Android, file in tests). */
    public static final class ResumeState {
        public String finalUrl, etag, lastModified, fileName;
        public long totalSize = -1;
        public boolean resumable;
        public List<Segment> segments = new ArrayList<>();
        public String serializeSegments() {
            StringBuilder b = new StringBuilder();
            for (Segment s : segments) { if (b.length() > 0) b.append(';'); b.append(s.serialize()); }
            return b.toString();
        }
        public static List<Segment> parseSegments(String s) {
            List<Segment> out = new ArrayList<>();
            if (s == null || s.isEmpty()) return out;
            for (String p : s.split(";")) if (!p.isEmpty()) out.add(Segment.parse(p));
            return out;
        }
    }

    public static final class ProbeInfo {
        public long totalSize = -1;
        public boolean resumable;
        public String fileName, finalUrl, etag, lastModified, mimeType;
        public int status;
    }

    public interface Listener {
        void onProbed(ProbeInfo info);
        void onProgress(long downloaded, long total, long speedBps, int activeConnections);
        /** Checkpoint: persist only after sink data is flushed (crash-safe). */
        void onCheckpoint(ResumeState state);
        void onCompleted(long totalBytes);
        void onPaused(ResumeState state);
        void onFailed(String error, boolean fatal);
    }

    public static final class EngineException extends Exception {
        public final boolean fatal;
        EngineException(String m, boolean fatal) { super(m); this.fatal = fatal; }
    }

    /** HTTP transport. Default is HttpURLConnection (Android); tests inject
     *  an in-process range server where raw sockets are unavailable. */
    public interface Transport {
        Response open(String url, Map<String, String> headers) throws IOException;
    }
    public static final class Response {
        public int code;
        public Map<String, String> headers = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        public InputStream body;
        /** Extra teardown (HttpURLConnection.disconnect, deregistration).
         *  Pause closes in-flight responses through here so a worker
         *  blocked in read() wakes immediately instead of after the
         *  30 s read timeout. */
        public Runnable onClose;
        private final AtomicBoolean closed = new AtomicBoolean();
        public String header(String name) { return headers.get(name); }
        public void close() {
            if (!closed.compareAndSet(false, true)) return;
            try { if (body != null) body.close(); } catch (Exception ignored) {}
            Runnable hook = onClose;
            if (hook != null) try { hook.run(); } catch (Exception ignored) {}
        }
    }
    public static final class HttpTransport implements Transport {
        private final ProxySpec proxySpec;
        public HttpTransport() { this(null); }
        public HttpTransport(ProxySpec proxySpec) { this.proxySpec = proxySpec; }
        @Override public Response open(String url, Map<String, String> headers) throws IOException {
            URL u = new URL(url);
            Proxy proxy = proxySpec == null ? null : proxySpec.toJavaProxy(url);
            HttpURLConnection c = (HttpURLConnection) (proxy == null
                    ? u.openConnection() : u.openConnection(proxy));
            // HTTP proxy auth: HttpURLConnection does not send credentials
            // from Proxy-Authorization automatically for plain http; set it
            // explicitly. For https CONNECT it uses Authenticator instead —
            // installed per-request below via a thread-local is not possible,
            // so Manager installs a global Authenticator for proxy auth.
            // SOCKS5 username/password likewise go through Authenticator
            // (java.net.Authenticator is consulted by the SOCKS impl).
            if (proxySpec != null && proxySpec.appliesTo(url)) {
                String pa = proxySpec.proxyAuthorization();
                if (pa != null && !headers.containsKey("Proxy-Authorization"))
                    c.setRequestProperty("Proxy-Authorization", pa);
            }
            c.setConnectTimeout(15_000);
            c.setReadTimeout(30_000);
            c.setInstanceFollowRedirects(false);
            for (Map.Entry<String, String> h : headers.entrySet())
                c.setRequestProperty(h.getKey(), h.getValue());
            Response r = new Response();
            try {
                r.code = c.getResponseCode();
                for (Map.Entry<String, List<String>> h : c.getHeaderFields().entrySet())
                    if (h.getKey() != null && !h.getValue().isEmpty())
                        r.headers.put(h.getKey(), h.getValue().get(0));
                r.body = r.code >= 400 ? c.getErrorStream() : c.getInputStream();
                if (r.body == null) r.body = new ByteArrayInputStream(new byte[0]);
                r.onClose = c::disconnect;
                return r;
            } catch (IOException | RuntimeException e) {
                try { c.disconnect(); } catch (Exception ignored) {}
                throw e;
            }
        }
    }

    // Per-host learned connection limits (upstream HostLimits table).
    private static final ConcurrentMap<String, Integer> HOST_LIMITS = new ConcurrentHashMap<>();
    private static final long MIN_SPLIT = 512 * 1024; // upstream min_split
    private static final int CHUNK = 64 * 1024;

    private final Request req;
    private final Sink sink;
    private final Listener listener;
    private final RateLimiter ownLimiter;
    private final AtomicBoolean paused = new AtomicBoolean(), cancelled = new AtomicBoolean();
    private final AtomicLong downloaded = new AtomicLong();
    private volatile List<Segment> segments = new ArrayList<>();
    private volatile ProbeInfo probe;
    private volatile int activeWorkers;
    private volatile long speedBps;
    private Thread coordinator;
    private volatile String failure;
    // Mirrors (upstream model.rs mirrors): validated URLs workers rotate
    // through round-robin; a failing mirror is benched for 60 s.
    private final List<String> mirrorUrls = new CopyOnWriteArrayList<>();
    private final ConcurrentMap<String, Long> mirrorBenchedUntil = new ConcurrentHashMap<>();
    private final AtomicInteger mirrorCursor = new AtomicInteger();
    public List<String> validatedMirrors() { return new ArrayList<>(mirrorUrls); }

    /** Next URL for a worker: primary + validated mirrors, skipping benched. */
    String nextMirrorUrl(String primary) {
        if (mirrorUrls.isEmpty()) return primary;
        List<String> all = new ArrayList<>();
        all.add(primary); all.addAll(mirrorUrls);
        long now = System.currentTimeMillis();
        for (int i = 0; i < all.size(); i++) {
            String u = all.get(Math.floorMod(mirrorCursor.getAndIncrement(), all.size()));
            Long until = mirrorBenchedUntil.get(u);
            if (until == null || until <= now) return u;
        }
        return primary; // all benched: primary is the fallback
    }
    void benchMirror(String url) {
        if (url != null && mirrorUrls.contains(url))
            mirrorBenchedUntil.put(url, System.currentTimeMillis() + 60_000);
    }
    boolean isBenched(String url) {
        Long u = mirrorBenchedUntil.get(url);
        return u != null && u > System.currentTimeMillis();
    }
    private volatile boolean failureFatal;

    public DownloadEngine(Request req, Sink sink, Listener listener) {
        this.req = req; this.sink = sink; this.listener = listener;
        this.ownLimiter = new RateLimiter(req.speedLimit);
    }

    @Override public void setSpeedLimit(long bps) { ownLimiter.setRate(bps); }
    public synchronized List<Segment> segmentsSnapshot() {
        List<Segment> copy = new ArrayList<>(segments.size());
        for (Segment s : segments) copy.add(new Segment(s.start, s.pos, s.end));
        return copy;
    }
    @Override public long downloaded() { return downloaded.get(); }
    @Override public long speedBps() { return speedBps; }
    @Override public int activeConnections() { return activeWorkers; }
    public ProbeInfo probeInfo() { return probe; }
    @Override public synchronized boolean isRunning() { return coordinator != null && coordinator.isAlive(); }

    @Override public synchronized void start() {
        if (coordinator != null && coordinator.isAlive()) return;
        coordinator = new Thread(this::run, "prism-engine");
        coordinator.setDaemon(true);
        coordinator.start();
    }

    // In-flight responses, closed on pause/cancel so blocked reads and
    // connects wake at once and the paused state lands promptly.
    private final Set<Response> activeResponses =
            Collections.newSetFromMap(new ConcurrentHashMap<>());

    @Override public void pause() {
        paused.set(true);
        for (Response r : activeResponses) r.close();
    }
    @Override public void cancel() { cancelled.set(true); pause(); }
    @Override public boolean isPausing() { return paused.get() || cancelled.get(); }

    /** Blocks until the coordinator finishes (tests). */
    @Override public void join(long timeoutMs) throws InterruptedException {
        if (coordinator != null) coordinator.join(timeoutMs);
    }

    // ------------------------------------------------------------------ probe
    private Map<String, String> baseHeaders() {
        Map<String, String> h = new LinkedHashMap<>();
        h.put("User-Agent", req.userAgent);
        h.put("Accept-Encoding", "identity");
        if (req.referer != null && !req.referer.isEmpty()) h.put("Referer", req.referer);
        if (req.cookies != null && !req.cookies.isEmpty()) h.put("Cookie", req.cookies);
        if (req.headers != null) h.putAll(req.headers);
        // Basic is preemptive (Phase 1 behaviour); Digest/NTLM wait for the
        // 401 challenge in openFollowing. auto = Basic preemptive, then
        // challenge-response if the server insists on Digest/NTLM.
        if (req.username != null && !req.username.isEmpty()
                && !"digest".equals(req.authMode) && !"ntlm".equals(req.authMode)) {
            h.put("Authorization", Auth.basic(req.username, req.password));
        }
        return h;
    }

    private Transport transport() {
        return req.transport != null ? req.transport : new HttpTransport(req.proxy);
    }

    /** Opens a response and tracks it so pause()/cancel() can close it. */
    private Response openTracked(Transport transport, String url,
                                 Map<String, String> headers) throws IOException {
        Response r = transport.open(url, headers);
        Runnable prev = r.onClose;
        r.onClose = () -> {
            activeResponses.remove(r);
            if (prev != null) prev.run();
        };
        activeResponses.add(r);
        // Pause raced with the connect: close immediately so the caller
        // unwinds instead of downloading into a paused engine.
        if (paused.get() || cancelled.get()) r.close();
        return r;
    }

    /** Follows redirects manually so the final URL is known (max 10, upstream). */
    private Response openFollowing(String url, String range, String ifRange) throws IOException {
        Transport transport = transport();
        String current = url;
        String authHeader = null;      // challenge-response Authorization
        boolean authTried = false;
        String firstHost = hostOf(req.url != null && !req.url.isEmpty() ? req.url : url);
        for (int i = 0; i <= 12; i++) {
            Map<String, String> h = baseHeaders();
            // Credentials stay on the host they were meant for: a redirect
            // to another host (Hugging Face -> its download CDN) goes
            // without Authorization/Cookie (Phase 5 hardening). Also applies
            // when workers/resumes fetch directly from a redirected finalUrl.
            if (firstHost != null && !firstHost.equalsIgnoreCase(hostOf(current))) {
                h.keySet().removeIf(k -> k != null
                        && (k.equalsIgnoreCase("Authorization") || k.equalsIgnoreCase("Cookie")));
                authHeader = null;
            }
            if (authHeader != null) h.put("Authorization", authHeader);
            if (range != null) h.put("Range", range);
            if (ifRange != null) h.put("If-Range", ifRange);
            Response r = openTracked(transport, current, h);
            if (r.code == 401 && !authTried
                    && req.username != null && !req.username.isEmpty()) {
                String challenge = r.header("WWW-Authenticate");
                String scheme = Auth.schemeOf(challenge);
                if ("ntlm".equals(req.authMode)) scheme = "ntlm";
                else if ("digest".equals(req.authMode)) scheme = "digest";
                else if ("basic".equals(req.authMode)) scheme = "basic";
                if ("digest".equals(scheme)) {
                    String uri = new URL(current).getFile();
                    authHeader = Auth.digest("GET", uri.isEmpty() ? "/" : uri,
                            req.username, req.password,
                            Auth.parseChallenge(Auth.challengeFor(challenge, "digest")),
                            null, 1);
                    authTried = true;
                    r.close();
                    continue;
                }
                if ("ntlm".equals(scheme)) {
                    // Type 1 -> expect 401 with type 2 -> type 3.
                    Map<String, String> h1 = new LinkedHashMap<>(h);
                    h1.put("Authorization", "NTLM " + Auth.ntlmType1(req.domain, "PRISM"));
                    r.close();
                    Response r2 = openTracked(transport, current, h1);
                    String ch2 = r2.header("WWW-Authenticate");
                    String token = null;
                    if (ch2 != null) {
                        for (String part : ch2.split(","))
                            if (part.trim().toLowerCase(Locale.ROOT).startsWith("ntlm "))
                                token = part.trim().substring(5).trim();
                    }
                    if (r2.code == 401 && token != null && !token.isEmpty()) {
                        authHeader = "NTLM " + Auth.ntlmType3(req.username, req.password,
                                req.domain, "PRISM", Auth.parseType2(token), null, 0);
                        authTried = true;
                        r2.close();
                        continue;
                    }
                    finalUrlHolder.set(current);
                    return r2;
                }
                if ("basic".equals(scheme)) {
                    authHeader = Auth.basic(req.username, req.password);
                    authTried = true;
                    r.close();
                    continue;
                }
            }
            if (r.code == 301 || r.code == 302 || r.code == 303 || r.code == 307 || r.code == 308) {
                String loc = r.header("Location");
                r.close();
                if (loc == null) throw new IOException("Redirect without Location");
                current = new URL(new URL(current), loc).toString();
                continue;
            }
            finalUrlHolder.set(current);
            return r;
        }
        throw new IOException("Too many redirects");
    }
    private final ThreadLocal<String> finalUrlHolder = new ThreadLocal<>();

    static String hostOf(String url) {
        try { return new URL(url).getHost(); } catch (Exception e) { return null; }
    }

    /** True when a redirect target is a different host than the start. */
    public static boolean crossHost(String from, String to) {
        String a = hostOf(from), b = hostOf(to);
        return a != null && b != null && !a.equalsIgnoreCase(b);
    }

    /** Validators round-tripped through SQLite come back as "" when the
     *  server never sent one (Db.read null -> ""). An empty validator is
     *  no validator: sending If-Range: "" makes strict servers answer
     *  200, which silently turned resume into a single-connection
     *  restart from zero. */
    static String validator(String v) {
        return v == null || v.trim().isEmpty() ? null : v;
    }

    public ProbeInfo probeOnly() throws IOException, EngineException {
        String ifRange = null;
        if (req.resume != null) {
            ifRange = validator(req.resume.etag);
            if (ifRange == null) ifRange = validator(req.resume.lastModified);
        }
        Response r = openFollowing(req.url, "bytes=0-0", ifRange);
        try {
            int code = r.code;
            if (code == 404 || code == 410) throw new EngineException("HTTP " + code, true);
            if (code == 401 || code == 403) throw new EngineException("HTTP " + code + " (authentication required)", true);
            ProbeInfo p = new ProbeInfo();
            p.status = code;
            p.finalUrl = finalUrlHolder.get();
            p.etag = r.header("ETag");
            p.lastModified = r.header("Last-Modified");
            p.mimeType = r.header("Content-Type");
            p.fileName = fileNameFrom(r.header("Content-Disposition"), p.finalUrl);
            if (code == 206) {
                p.resumable = true;
                String cr = r.header("Content-Range"); // bytes 0-0/12345
                if (cr != null && cr.contains("/")) {
                    String total = cr.substring(cr.indexOf('/') + 1).trim();
                    if (!"*".equals(total)) p.totalSize = parseLongSafe(total, -1);
                }
            } else if (code == 200) {
                p.resumable = false;
                String len = r.header("Content-Length");
                p.totalSize = len == null ? -1 : parseLongSafe(len, -1);
                if (req.resume != null && req.resume.totalSize > 0
                        && p.totalSize > 0 && p.totalSize != req.resume.totalSize)
                    throw new EngineException("File changed on server (size differs)", true);
            } else {
                throw new EngineException("HTTP " + code, code < 500);
            }
            return p;
        } finally {
            finalUrlHolder.remove();
            r.close();
        }
    }

    /** Probes each mirror; keeps those with the same size (and ETag when
     *  both sides send one) as the primary. Bad mirrors are dropped, not
     *  fatal — the primary still downloads. */
    private void validateMirrors() {
        mirrorUrls.clear();
        if (req.mirrors == null) return;
        String pEtag = validator(probe.etag);
        for (String m : req.mirrors) {
            if (m == null || m.trim().isEmpty() || m.equals(req.url)) continue;
            try {
                DownloadEngine probeEngine = new DownloadEngine(copyRequestFor(m), null, null);
                ProbeInfo mp = probeEngine.probeOnly();
                boolean sizeOk = probe.totalSize <= 0 || mp.totalSize == probe.totalSize;
                String mEtag = validator(mp.etag);
                boolean etagOk = pEtag == null || mEtag == null || pEtag.equals(mEtag);
                if (sizeOk && etagOk && mp.resumable == probe.resumable)
                    mirrorUrls.add(mp.finalUrl != null ? mp.finalUrl : m.trim());
            } catch (Exception ignored) {
                // unreachable/invalid mirror: skip it
            }
        }
    }

    private Request copyRequestFor(String url) {
        Request r = new Request();
        r.url = url; r.connections = req.connections; r.maxRetries = req.maxRetries;
        r.username = req.username; r.password = req.password; r.authMode = req.authMode;
        r.domain = req.domain; r.userAgent = req.userAgent; r.referer = req.referer;
        r.cookies = req.cookies; r.headers = req.headers; r.proxy = req.proxy;
        r.transport = req.transport;
        return r;
    }

    /** Probes a candidate replacement URL (change-URL / refresh address):
     *  the caller compares size/validators before switching. */
    public ProbeInfo probeUrl(String url) throws IOException, EngineException {
        return new DownloadEngine(copyRequestFor(url), null, null).probeOnly();
    }

    public static String fileNameFrom(String disposition, String url) {
        if (disposition != null) {
            String lower = disposition.toLowerCase(Locale.ROOT);
            int i = lower.indexOf("filename*=");
            if (i >= 0) {
                String v = disposition.substring(i + 10).trim();
                int q = v.indexOf("''");
                if (q >= 0) v = v.substring(q + 2);
                v = v.replaceAll("[\";].*$", "");
                try { return sanitize(URLDecoder.decode(v, "UTF-8")); } catch (Exception ignored) {}
            }
            i = lower.indexOf("filename=");
            if (i >= 0) {
                String v = disposition.substring(i + 9).trim().replaceAll("^\"|\";.*$|\"$", "");
                if (!v.isEmpty()) return sanitize(v);
            }
        }
        try {
            String path = new URL(url).getPath();
            String name = path.substring(path.lastIndexOf('/') + 1);
            if (!name.isEmpty()) return sanitize(URLDecoder.decode(name, "UTF-8"));
        } catch (Exception ignored) {}
        return "download";
    }

    public static String sanitize(String name) {
        if (name == null) return "download";
        name = name.replaceAll("[\\\\/:*?\"<>|\\x00-\\x1f]", "_").trim();
        if (name.isEmpty() || name.equals(".") || name.equals("..")) return "download";
        // Filesystem component limit is 255 bytes; long video titles must
        // not fail creation forever. Cap at 200 bytes, keep tail (part+ext).
        while (name.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > 200) {
            int dot = name.lastIndexOf('.');
            String ext = dot > 0 && name.length() - dot <= 12
                    ? name.substring(dot) : "";
            int keep = Math.max(16, 180 - ext.length());
            name = name.substring(0, Math.min(keep, name.length())) + ext;
            if (name.length() <= keep + ext.length()
                    && name.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > 200)
                name = name.substring(0, name.length() / 2) + ext;
        }
        return name;
    }

    static long parseLongSafe(String s, long fallback) {
        try { return Long.parseLong(s.trim()); }
        catch (Exception e) { return fallback; }
    }

    // -------------------------------------------------------------------- run
    private void run() {
        try {
            probe = probeOnly();
            validateMirrors();
            listener.onProbed(probe);
            boolean resuming = req.resume != null && probe.resumable
                    && req.resume.totalSize == probe.totalSize && !req.resume.segments.isEmpty()
                    && validatorsMatch();
            if (probe.resumable && probe.totalSize > 0) {
                sink.setLength(probe.totalSize);
                if (resuming) {
                    segments = new ArrayList<>();
                    long done = 0;
                    for (Segment s : req.resume.segments) {
                        Segment copy = new Segment(s.start, s.pos, s.end);
                        segments.add(copy); done += copy.downloaded();
                    }
                    downloaded.set(done);
                } else {
                    segments = initialSegments(probe.totalSize, effectiveConnections());
                    downloaded.set(0);
                }
                runWorkers();
            } else {
                segments = new ArrayList<>(Collections.singletonList(new Segment(0, 0, Math.max(probe.totalSize, 0))));
                downloaded.set(0);
                runSingle();
            }
            if (cancelled.get()) { checkpoint(); listener.onPaused(state()); return; }
            if (paused.get()) { checkpoint(); listener.onPaused(state()); return; }
            if (failure != null) { checkpoint(); listener.onFailed(failure, failureFatal); return; }
            sink.sync();
            if (probe.totalSize > 0 && sink.length() != probe.totalSize)
                sink.setLength(probe.totalSize);
            listener.onCompleted(downloaded.get());
        } catch (EngineException e) {
            listener.onFailed(e.getMessage(), e.fatal);
        } catch (Exception e) {
            if (paused.get() || cancelled.get()) { checkpointQuiet(); listener.onPaused(state()); }
            else listener.onFailed(String.valueOf(e.getMessage()), false);
        } finally {
            finalUrlHolder.remove();
            try { sink.close(); } catch (Exception ignored) {}
        }
    }

    private boolean validatorsMatch() {
        ResumeState r = req.resume;
        String rEtag = validator(r.etag), pEtag = validator(probe.etag);
        if (rEtag != null && pEtag != null && !rEtag.equals(pEtag))
            return false;
        String rLm = validator(r.lastModified), pLm = validator(probe.lastModified);
        if (rLm != null && pLm != null && !rLm.equals(pLm))
            return false;
        // A validator present on only one side (CDN node variance, ""
        // from SQLite) is not proof the file changed: size already
        // matched and If-Range was sent on the probe when known.
        return true;
    }

    private int effectiveConnections() {
        int want = Math.max(1, Math.min(32, req.connections));
        try {
            String host = new URL(req.url).getHost();
            Integer limit = HOST_LIMITS.get(host);
            if (limit != null) want = Math.min(want, Math.max(1, limit));
        } catch (Exception ignored) {}
        return want;
    }

    private List<Segment> initialSegments(long total, int conns) {
        List<Segment> out = new ArrayList<>();
        long per = Math.max(1, total / conns);
        for (int i = 0; i < conns; i++) {
            long start = i * per;
            if (start >= total) break;
            long end = (i == conns - 1) ? total : Math.min(total, start + per);
            out.add(new Segment(start, start, end));
        }
        return out;
    }

    private ResumeState state() {
        ResumeState s = new ResumeState();
        if (probe != null) {
            s.finalUrl = probe.finalUrl; s.etag = probe.etag;
            s.lastModified = probe.lastModified; s.fileName = probe.fileName;
            s.totalSize = probe.totalSize; s.resumable = probe.resumable;
        }
        s.segments = segmentsSnapshot();
        // Paused/failed while still connecting (probe never landed):
        // keep the checkpoint we were resumed from instead of reporting
        // an empty state that would wipe it in the database.
        if (req.resume != null) {
            if (s.segments.isEmpty() && !req.resume.segments.isEmpty()) {
                for (Segment seg : req.resume.segments)
                    s.segments.add(new Segment(seg.start, seg.pos, seg.end));
            }
            if (s.totalSize <= 0) s.totalSize = req.resume.totalSize;
            if (validator(s.etag) == null) s.etag = validator(req.resume.etag);
            if (validator(s.lastModified) == null)
                s.lastModified = validator(req.resume.lastModified);
            if (s.finalUrl == null || s.finalUrl.isEmpty())
                s.finalUrl = req.resume.finalUrl;
            if (probe == null) s.resumable = req.resume.resumable;
        }
        return s;
    }

    private void checkpoint() {
        try { sink.sync(); } catch (Exception ignored) {}
        listener.onCheckpoint(state());
    }
    private void checkpointQuiet() { try { checkpoint(); } catch (Exception ignored) {} }

    /** Steal half of the largest remaining segment (upstream work stealing). */
    private synchronized Segment steal() {
        Segment best = null;
        for (Segment s : segments) if (best == null || s.remaining() > best.remaining()) best = s;
        if (best == null || best.remaining() < 2 * MIN_SPLIT) return null;
        long mid = best.pos + best.remaining() / 2;
        mid &= ~4095L; // 4 KiB aligned like upstream
        if (mid <= best.pos || mid >= best.end) return null;
        Segment stolen = new Segment(mid, mid, best.end);
        best.end = mid;
        segments.add(stolen);
        return stolen;
    }

    private void runWorkers() throws InterruptedException {
        int conns = effectiveConnections();
        // Seed queue with unfinished segments, then workers steal when idle.
        Queue<Segment> queue = new ConcurrentLinkedQueue<>();
        synchronized (this) { for (Segment s : segments) if (!s.done()) queue.add(s); }
        AtomicInteger alive = new AtomicInteger();
        long lastCheckpoint = System.currentTimeMillis();
        long lastBytes = downloaded.get(); long lastTime = System.nanoTime();

        List<Thread> pool = new ArrayList<>();
        for (int i = 0; i < conns; i++) {
            Thread t = new Thread(() -> {
                alive.incrementAndGet();
                try {
                    while (!paused.get() && !cancelled.get() && failure == null) {
                        Segment seg = queue.poll();
                        if (seg == null) seg = steal();
                        if (seg == null) break;
                        if (!fetchSegment(seg)) break;
                    }
                } finally { alive.decrementAndGet(); }
            }, "prism-worker-" + i);
            t.setDaemon(true); pool.add(t); t.start();
        }
        while (true) {
            boolean anyAlive = false;
            for (Thread t : pool) if (t.isAlive()) { anyAlive = true; break; }
            activeWorkers = alive.get();
            long now = System.nanoTime();
            long bytes = downloaded.get();
            double dt = (now - lastTime) / 1e9;
            if (dt >= 0.25) { // upstream 4 Hz progress tick
                speedBps = (long) ((bytes - lastBytes) / dt);
                lastBytes = bytes; lastTime = now;
                listener.onProgress(bytes, probe.totalSize, speedBps, activeWorkers);
            }
            if (System.currentTimeMillis() - lastCheckpoint >= 2000 && !paused.get()) {
                lastCheckpoint = System.currentTimeMillis();
                checkpointQuiet();
            }
            if (!anyAlive) break;
            Thread.sleep(50);
        }
        activeWorkers = 0; speedBps = 0;
        listener.onProgress(downloaded.get(), probe.totalSize, 0, 0);
        // Incomplete without pause/failure means workers gave up.
        if (!paused.get() && !cancelled.get() && failure == null && downloaded.get() < probe.totalSize)
            { failure = "Download stalled"; failureFatal = false; }
    }

    /** Fetches one segment with retries/backoff. False = stop this worker. */
    private boolean fetchSegment(Segment seg) {
        int failures = 0;
        byte[] buf = new byte[CHUNK];
        while (!seg.done() && !paused.get() && !cancelled.get() && failure == null) {
            long before = seg.pos;
            String usedUrl = null;
            try {
                String primary = probe.finalUrl != null ? probe.finalUrl : req.url;
                usedUrl = nextMirrorUrl(primary);
                Response c = openFollowing(usedUrl, "bytes=" + seg.pos + "-" + (seg.end - 1), null);
                int code = c.code;
                if (code == 429 || code == 503 || code == 403) {
                    c.close();
                    if (code != 403 || activeWorkers > 1) {
                        learnHostLimit();
                    }
                    if (code == 403 && activeWorkers <= 1) {
                        failure = "HTTP 403"; failureFatal = true;
                        return false;
                    }
                    throw new IOException("HTTP " + code);
                }
                if (code == 404 || code == 410 || code == 401) {
                    c.close();
                    failure = "HTTP " + code; failureFatal = true;
                    return false;
                }
                if (code == 416) {
                    String cr = c.header("Content-Range");
                    c.close();
                    if (seg.remaining() <= 0) return true;
                    if (cr != null && cr.contains("/")) {
                        String totalStr = cr.substring(cr.indexOf('/') + 1).trim();
                        long serverTotal = parseLongSafe(totalStr, -1);
                        if (serverTotal >= 0 && serverTotal != probe.totalSize) {
                            failure = "File changed on server (size differs)";
                            failureFatal = true;
                            return false;
                        }
                    }
                    failure = "HTTP 416 (range not satisfiable)";
                    failureFatal = true;
                    return false;
                }
                if (code != 206) { c.close(); throw new IOException("HTTP " + code + " (range not honoured)"); }
                try (InputStream in = c.body) {
                    while (!seg.done() && !paused.get() && !cancelled.get()) {
                        int want = (int) Math.min(buf.length, seg.remaining());
                        if (want <= 0) break; // tail stolen while reading
                        int n = in.read(buf, 0, want);
                        if (n < 0) break;
                        if (n == 0) continue;
                        // End may have shrunk (steal) during the read:
                        // never write/count past the current end.
                        n = (int) Math.min(n, seg.remaining());
                        if (n <= 0) break;
                        if (!throttle(n)) break; // paused: chunk refetched on resume
                        sink.writeAt(seg.pos, buf, 0, n);
                        seg.pos += n;
                        downloaded.addAndGet(n);
                    }
                } finally {
                    finalUrlHolder.remove();
                    c.close();
                }
                if (seg.done() || paused.get() || cancelled.get()) return true;
                throw new IOException("Connection closed early");
            } catch (IOException e) {
                finalUrlHolder.remove();
                if (paused.get() || cancelled.get()) return false;
                String msg = String.valueOf(e.getMessage());
                if (msg.contains("No space") || msg.contains("ENOSPC")) {
                    failure = "Not enough free space on this device.";
                    failureFatal = true;
                    return false;
                }
                benchMirror(usedUrl);
                // Trickle-then-drop must not reset retries forever.
                if (seg.pos - before > 64 * 1024) failures = 0; else failures++;
                if (failures > req.maxRetries) {
                    failure = String.valueOf(e.getMessage()); failureFatal = false;
                    return false;
                }
                long backoff = Math.min(30_000, 500L << Math.min(failures, 6));
                backoff += (long) (Math.random() * 250); // jitter
                if (!sleepUnlessPaused(backoff)) return false;
            }
        }
        return true;
    }

    private void learnHostLimit() {
        try {
            String host = new URL(req.url).getHost();
            int current = Math.max(1, activeWorkers - 1);
            HOST_LIMITS.merge(host, current, Math::min);
        } catch (Exception ignored) {}
    }

    /** False when pause/cancel landed while waiting: the caller must not
     *  write the chunk (its segment position stays put, so resume
     *  refetches it) and the worker stops promptly. */
    private boolean throttle(int bytes) {
        // Acquire in <=16 KiB slices through [download, queue, global] limiters.
        int left = bytes;
        while (left > 0) {
            int slice = Math.min(left, 16 * 1024);
            if (!ownLimiter.acquire(slice, this::isPausing)) return false;
            for (RateLimiter l : req.extraLimiters)
                if (!l.acquire(slice, this::isPausing)) return false;
            left -= slice;
        }
        return true;
    }

    /** Backoff sleep that Pause interrupts instead of riding out. */
    private boolean sleepUnlessPaused(long ms) {
        long end = System.currentTimeMillis() + ms;
        while (System.currentTimeMillis() < end) {
            if (isPausing()) return false;
            try {
                Thread.sleep(Math.min(100, end - System.currentTimeMillis()));
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return !isPausing();
    }

    /** No range support: single connection, restarts from zero (upstream). */
    private void runSingle() throws IOException, InterruptedException {
        int failures = 0;
        byte[] buf = new byte[CHUNK];
        while (!paused.get() && !cancelled.get() && failure == null) {
            String usedUrl = null;
            try {
                usedUrl = nextMirrorUrl(probe.finalUrl != null ? probe.finalUrl : req.url);
                Response c = openFollowing(usedUrl, null, null);
                int code = c.code;
                if (code != 200) { c.close(); throw new IOException("HTTP " + code); }
                sink.setLength(0);
                downloaded.set(0);
                long pos = 0;
                long lastTime = System.nanoTime(); long lastBytes = 0;
                try (InputStream in = c.body) {
                    int n;
                    while ((n = in.read(buf)) >= 0 && !paused.get() && !cancelled.get()) {
                        if (n == 0) continue;
                        if (!throttle(n)) break; // paused mid-throttle
                        sink.writeAt(pos, buf, 0, n);
                        pos += n; downloaded.set(pos);
                        segments.get(0).pos = pos;
                        long now = System.nanoTime();
                        if ((now - lastTime) / 1e9 >= 0.25) {
                            speedBps = (long) ((pos - lastBytes) / ((now - lastTime) / 1e9));
                            lastBytes = pos; lastTime = now;
                            listener.onProgress(pos, probe.totalSize, speedBps, 1);
                        }
                    }
                } finally {
                    finalUrlHolder.remove();
                    c.close();
                }
                if (paused.get() || cancelled.get()) { speedBps = 0; return; }
                if (probe.totalSize > 0 && pos < probe.totalSize) throw new IOException("Connection closed early");
                segments.get(0).end = pos;
                speedBps = 0;
                return;
            } catch (IOException e) {
                finalUrlHolder.remove();
                if (paused.get() || cancelled.get()) { speedBps = 0; return; }
                String msg = String.valueOf(e.getMessage());
                if (msg.contains("No space") || msg.contains("ENOSPC")) {
                    failure = "Not enough free space on this device.";
                    failureFatal = true;
                    speedBps = 0;
                    return;
                }
                benchMirror(usedUrl);
                if (++failures > req.maxRetries) { failure = String.valueOf(e.getMessage()); speedBps = 0; return; }
                if (!sleepUnlessPaused(Math.min(30_000, 500L << Math.min(failures, 6)))) { speedBps = 0; return; }
            }
        }
        speedBps = 0;
    }
}
