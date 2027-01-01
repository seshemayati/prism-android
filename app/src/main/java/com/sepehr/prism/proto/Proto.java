package com.sepehr.prism.proto;

import com.sepehr.prism.core.Auth;
import com.sepehr.prism.core.ProxySpec;
import com.sepehr.prism.engine.DownloadEngine;
import com.sepehr.prism.engine.RateLimiter;
import com.sepehr.prism.engine.Runner;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

/**
 * Shared Phase 3 plumbing: kind detection, an HTTP fetcher abstraction
 * (real transport on Android, in-process fakes in tests — this VM blocks
 * Java sockets), persisted-state encoding and the runner base class with
 * speed accounting and hierarchical rate limiting like the HTTP engine.
 */
public final class Proto {
    private Proto() {}

    // ------------------------------------------------------------ kinds
    /** http | hls | dash | ftp | torrent, from the address alone. */
    public static String kindOf(String url) {
        if (url == null) return "http";
        String u = url.trim().toLowerCase(Locale.ROOT);
        if (u.startsWith("magnet:")) return "torrent";
        if (u.startsWith("ftp://") || u.startsWith("ftps://")) return "ftp";
        String path = u;
        int q = path.indexOf('?'); if (q >= 0) path = path.substring(0, q);
        int h = path.indexOf('#'); if (h >= 0) path = path.substring(0, h);
        if (path.endsWith(".m3u8") || path.endsWith(".m3u")) return "hls";
        if (path.endsWith(".mpd")) return "dash";
        if (path.endsWith(".torrent")) return "torrent";
        return "http";
    }

    /** Kind from a probed Content-Type (add-URL flow), or null. */
    public static String kindOfContentType(String contentType) {
        if (contentType == null) return null;
        String c = contentType.toLowerCase(Locale.ROOT);
        if (c.contains("mpegurl") || c.contains("x-mpegurl")) return "hls";
        if (c.contains("dash+xml")) return "dash";
        if (c.contains("x-bittorrent")) return "torrent";
        return null;
    }

    public static boolean isStreamKind(String kind) {
        return "hls".equals(kind) || "dash".equals(kind);
    }

    // ------------------------------------------------------------ events
    public interface Events {
        /** Total/resumable known (total -1 = unknown, e.g. live). */
        void onProbed(long totalSize, boolean resumable);
        void onProgress(long downloaded, long total, long speedBps,
                        int activeConnections, long uploaded);
        /** Persist this opaque resume state (SQLite proto_state). */
        void onCheckpoint(String state);
        /** Download finished. A torrent runner may keep seeding after this. */
        void onCompleted(long totalBytes);
        void onPaused(String state);
        void onFailed(String error);
        /** Runner thread ended (after completion, seeding stop, pause…). */
        void onStopped();
    }

    // ------------------------------------------------------------ fetcher
    public static final class FetchResult implements Closeable {
        public int code;
        public String contentType, finalUrl;
        public InputStream body;
        Closeable closeable;
        @Override public void close() {
            if (closeable != null) {
                try { closeable.close(); } catch (Exception ignored) {}
                closeable = null;
            }
            if (body != null) {
                try { body.close(); } catch (Exception ignored) {}
            }
        }
        public byte[] readAll() throws IOException {
            try { return readFully(body); }
            finally { close(); }
        }
        public String readText() throws IOException {
            return new String(readAll(), StandardCharsets.UTF_8);
        }
    }

    /** HTTP(S) GET abstraction. rangeStart < 0 = whole resource. */
    public interface Fetcher {
        FetchResult open(String url, Map<String, String> headers,
                         long rangeStart, long rangeEndInclusive) throws IOException;
    }

    public static byte[] readFully(InputStream in) throws IOException {
        if (in == null) return new byte[0];
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[64 * 1024];
        int n;
        while ((n = in.read(buf)) >= 0) {
            if (n > 0) out.write(buf, 0, n);
        }
        return out.toByteArray();
    }

    /** Production fetcher over the HTTP engine's transport (proxy/auth/
     *  headers/referer/cookies exactly like a plain download). */
    public static final class HttpFetcher implements Fetcher {
        public String userAgent = "Prism/1.1.2 (Android)";
        public String referer, cookies, username, password;
        public Map<String, String> headers = new LinkedHashMap<>();
        public ProxySpec proxy;
        public DownloadEngine.Transport transport; // tests

        private static String hostOf(String u) {
            try { return new URL(u).getHost(); } catch (Exception e) { return ""; }
        }

        private static boolean sameHost(String a, String b) {
            String ha = hostOf(a), hb = hostOf(b);
            return ha != null && hb != null && !ha.isEmpty() && ha.equalsIgnoreCase(hb);
        }

        @Override public FetchResult open(String url, Map<String, String> extra,
                                          long rangeStart, long rangeEnd) throws IOException {
            DownloadEngine.Transport t = transport != null ? transport
                    : new DownloadEngine.HttpTransport(proxy);
            String origin = url;
            String current = url;
            for (int hop = 0; hop <= 10; hop++) {
                boolean crossHost = hop > 0 && !sameHost(origin, current);
                Map<String, String> h = new LinkedHashMap<>();
                h.put("User-Agent", userAgent);
                h.put("Accept-Encoding", "identity");
                if (referer != null && !referer.isEmpty()) h.put("Referer", referer);
                if (!crossHost && cookies != null && !cookies.isEmpty()) h.put("Cookie", cookies);
                if (headers != null) {
                    for (Map.Entry<String, String> e : headers.entrySet()) {
                        String k = e.getKey();
                        if (crossHost && ("authorization".equalsIgnoreCase(k)
                                || "cookie".equalsIgnoreCase(k))) continue;
                        h.put(k, e.getValue());
                    }
                }
                if (!crossHost && username != null && !username.isEmpty())
                    h.put("Authorization", Auth.basic(username, password));
                if (extra != null) {
                    for (Map.Entry<String, String> e : extra.entrySet()) {
                        String k = e.getKey();
                        if (crossHost && ("authorization".equalsIgnoreCase(k)
                                || "cookie".equalsIgnoreCase(k))) continue;
                        h.put(k, e.getValue());
                    }
                }
                if (rangeStart >= 0)
                    h.put("Range", "bytes=" + rangeStart + "-"
                            + (rangeEnd >= rangeStart ? String.valueOf(rangeEnd) : ""));
                DownloadEngine.Response r = t.open(current, h);
                if (r.code == 301 || r.code == 302 || r.code == 303
                        || r.code == 307 || r.code == 308) {
                    String loc = r.header("Location");
                    r.close();
                    if (loc == null) throw new IOException("redirect without Location");
                    current = resolve(current, loc);
                    continue;
                }
                FetchResult fr = new FetchResult();
                fr.code = r.code;
                fr.contentType = r.header("Content-Type");
                fr.finalUrl = current;
                fr.body = r.body;
                fr.closeable = r::close;
                return fr;
            }
            throw new IOException("too many redirects");
        }
    }

    public static String resolve(String base, String ref) {
        if (ref == null) return base;
        try { return new URL(new URL(base), ref).toString(); }
        catch (Exception e) { return ref; }
    }

    // ------------------------------------------------- persisted state codec
    /** proto_state is "key=value" lines; values are URL-encoded so any
     *  playlist/tracker URL survives. Additive and human-inspectable. */
    public static String encodeState(Map<String, String> map) {
        StringBuilder b = new StringBuilder();
        for (Map.Entry<String, String> e : map.entrySet()) {
            if (e.getValue() == null) continue;
            if (b.length() > 0) b.append('\n');
            b.append(e.getKey()).append('=')
             .append(encode(e.getValue()));
        }
        return b.toString();
    }

    public static Map<String, String> decodeState(String state) {
        Map<String, String> out = new LinkedHashMap<>();
        if (state == null) return out;
        for (String line : state.split("\n")) {
            int eq = line.indexOf('=');
            if (eq <= 0) continue;
            try {
                out.put(line.substring(0, eq),
                        URLDecoder.decode(line.substring(eq + 1), "UTF-8"));
            } catch (Exception ignored) {}
        }
        return out;
    }

    private static String encode(String v) {
        try { return URLEncoder.encode(v, "UTF-8"); }
        catch (Exception e) { return v; }
    }
    public static long stateLong(Map<String, String> s, String k, long def) {
        try { return Long.parseLong(s.getOrDefault(k, "")); }
        catch (Exception e) { return def; }
    }
    public static int stateInt(Map<String, String> s, String k, int def) {
        return (int) stateLong(s, k, def);
    }

    // ------------------------------------------------------------ hex/base64
    public static String hex(byte[] bytes) {
        StringBuilder b = new StringBuilder(bytes.length * 2);
        for (byte v : bytes) b.append(String.format(Locale.US, "%02x", v & 0xff));
        return b.toString();
    }
    public static byte[] unhex(String s) {
        String t = s.trim().toLowerCase(Locale.ROOT);
        if (t.startsWith("0x")) t = t.substring(2);
        if (t.length() % 2 == 1) t = "0" + t;
        byte[] out = new byte[t.length() / 2];
        for (int i = 0; i < out.length; i++)
            out[i] = (byte) Integer.parseInt(t.substring(i * 2, i * 2 + 2), 16);
        return out;
    }
    public static String b64(byte[] bytes) {
        return Base64.getEncoder().encodeToString(bytes);
    }
    public static byte[] unb64(String s) {
        if (s == null || s.isEmpty()) return new byte[0];
        return Base64.getDecoder().decode(s.trim());
    }

    // ------------------------------------------------------------ base runner
    /**
     * Thread + pause/cancel + speed sampling + limiter chain shared by the
     * protocol runners. Subclasses implement run() and report through the
     * protected helpers; the wrapper guarantees exactly one terminal
     * callback (completed is reported by the subclass when the download
     * itself finishes — seeding may continue — then onStopped at thread end,
     * or onPaused / onFailed).
     */
    public static abstract class BaseRunner implements Runner {
        protected final Events events;
        protected final RateLimiter ownLimiter;
        protected final List<RateLimiter> extraLimiters;
        protected final AtomicBoolean paused = new AtomicBoolean();
        protected final AtomicBoolean cancelled = new AtomicBoolean();
        protected final AtomicLong downloadedBytes = new AtomicLong();
        protected final AtomicLong uploadedBytes = new AtomicLong();
        protected volatile long totalBytes = -1;
        protected volatile int activeConns;
        private volatile Thread thread;
        private volatile boolean completedReported;
        private long lastSampleAt, lastSampleBytes;
        private volatile long speed;

        protected BaseRunner(Events events, long speedLimit,
                             List<RateLimiter> extraLimiters) {
            this.events = events;
            this.ownLimiter = new RateLimiter(speedLimit);
            this.extraLimiters = extraLimiters == null
                    ? new ArrayList<>() : extraLimiters;
        }

        protected abstract void run() throws Exception;
        /** Current resume state for pause/checkpoint callbacks. */
        public abstract String state();

        @Override public final void start() {
            thread = new Thread(() -> {
                try {
                    run();
                    if (cancelled.get() || paused.get()) {
                        if (!completedReported) events.onPaused(state());
                    }
                } catch (InterruptedException e) {
                    if (!completedReported) events.onPaused(state());
                } catch (Exception e) {
                    if (paused.get() || cancelled.get()) {
                        if (!completedReported) events.onPaused(state());
                    } else {
                        events.onFailed(e.getMessage() == null
                                ? e.toString() : e.getMessage());
                    }
                } finally {
                    // The runner owns its sink(s): Manager opens a fresh
                    // one per start, so close before onStopped lets the
                    // next run reopen the file (no leaked MediaStore/SAF
                    // descriptors across pause/resume cycles).
                    try { closeSinks(); } catch (Exception ignored) {}
                    events.onStopped();
                }
            }, "prism-proto");
            thread.setDaemon(true);
            thread.start();
        }

        /** Close sink(s) this runner owns; torrent has none. */
        protected void closeSinks() throws Exception {}

        @Override public void pause() { paused.set(true); }
        @Override public void cancel() { cancelled.set(true); paused.set(true); }
        @Override public boolean isPausing() {
            return paused.get() || cancelled.get();
        }
        public boolean stopRequested() { return paused.get() || cancelled.get(); }
        @Override public void join(long timeoutMs) throws InterruptedException {
            Thread t = thread;
            if (t != null) t.join(timeoutMs);
        }
        @Override public boolean isRunning() {
            Thread t = thread;
            return t != null && t.isAlive();
        }
        @Override public long downloaded() { return downloadedBytes.get(); }
        public long uploaded() { return uploadedBytes.get(); }
        @Override public long speedBps() { return speed; }
        @Override public int activeConnections() { return activeConns; }
        @Override public void setSpeedLimit(long bps) { ownLimiter.setRate(bps); }

        /** Acquire download bandwidth from own + queue + global limiters,
         *  in slices so a segment larger than the per-second rate cannot
         *  deadlock and Pause lands while waiting. */
        protected boolean throttle(int bytes) {
            int left = Math.max(1, bytes);
            while (left > 0) {
                int slice = Math.min(left, 16 * 1024);
                if (!ownLimiter.acquire(slice, this::stopRequested))
                    return false;
                for (RateLimiter l : extraLimiters)
                    if (!l.acquire(slice, this::stopRequested)) return false;
                left -= slice;
            }
            return true;
        }

        protected void progress() {
            long now = System.currentTimeMillis();
            long done = downloadedBytes.get();
            if (lastSampleAt > 0 && now > lastSampleAt) {
                long inst = (done - lastSampleBytes) * 1000 / (now - lastSampleAt);
                speed = speed == 0 ? inst : (speed * 2 + inst) / 3;
                if (inst == 0 && now - lastSampleAt > 2000) speed = 0;
            }
            lastSampleAt = now;
            lastSampleBytes = done;
            events.onProgress(done, totalBytes, speed, activeConns,
                    uploadedBytes.get());
        }

        protected void checkpoint() { events.onCheckpoint(state()); }
        protected void reportCompleted(long total) {
            completedReported = true;
            events.onCompleted(total);
        }
        public boolean completedReported() { return completedReported; }

        protected void sleepInterruptibly(long ms) throws InterruptedException {
            long end = System.currentTimeMillis() + ms;
            while (System.currentTimeMillis() < end && !stopRequested())
                Thread.sleep(Math.min(100, end - System.currentTimeMillis()));
        }
    }

    /** Parallel in-order segment assembly used by HLS and DASH: workers fetch
     *  a window of segments ahead, bytes are written to the sink strictly in
     *  playlist order (segment sizes are unknown before fetching, so output
     *  offsets only exist in order). Memory is bounded by the window. */
    public static final class SegmentWindow {
        public interface FetchOne { byte[] fetch(int index) throws Exception; }
        public interface Written { void written(int index, long bytes) throws Exception; }

        public static void run(int from, int toExclusive, int workers,
                               FetchOne fetch, com.sepehr.prism.engine.Sink sink,
                               long startOffset, Written written,
                               java.util.function.BooleanSupplier stop) throws Exception {
            int window = Math.max(1, workers);
            ExecutorService pool = Executors.newFixedThreadPool(window);
            try {
                Map<Integer, Future<byte[]>> futures = new HashMap<>();
                int nextFetch = from;
                long offset = startOffset;
                for (int i = from; i < toExclusive; i++) {
                    while (nextFetch < Math.min(toExclusive, i + window)) {
                        final int idx = nextFetch++;
                        futures.put(idx, pool.submit(() -> fetch.fetch(idx)));
                    }
                    if (stop.getAsBoolean()) throw new InterruptedException("paused");
                    byte[] data;
                    try { data = futures.remove(i).get(); }
                    catch (ExecutionException e) {
                        Throwable c = e.getCause();
                        if (c instanceof Exception) throw (Exception) c;
                        throw e;
                    }
                    if (data.length > 0) sink.writeAt(offset, data, 0, data.length);
                    offset += data.length;
                    written.written(i, data.length);
                }
            } finally {
                pool.shutdownNow();
            }
        }
    }
}
