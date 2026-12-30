import com.sepehr.prism.engine.*;
import com.sun.net.httpserver.*;
import java.io.*;
import java.net.InetSocketAddress;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

/**
 * JVM tests for the Android-independent engine against a local range server:
 * 1) multi-connection download byte-identical (SHA-256)
 * 2) pause + resume byte-identical
 * 3) resume after simulated process restart from persisted state file
 * 4) speed limit roughly honoured
 * 5) single-connection fallback when server ignores Range
 */
public class EngineTest {
    static byte[] DATA;
    static HttpServer server;
    static int port;

    static final class FileSink implements Sink {
        final RandomAccessFile raf;
        FileSink(Path p) throws IOException { raf = new RandomAccessFile(p.toFile(), "rw"); }
        public synchronized void writeAt(long off, byte[] b, int o, int l) throws IOException {
            raf.seek(off); raf.write(b, o, l);
        }
        public synchronized void setLength(long len) throws IOException { raf.setLength(len); }
        public synchronized long length() throws IOException { return raf.length(); }
        public synchronized void sync() throws IOException { raf.getFD().sync(); }
        public synchronized void close() throws IOException { raf.close(); }
    }

    static final class Result implements DownloadEngine.Listener {
        final CountDownLatch done = new CountDownLatch(1);
        volatile String outcome = "none", error = "";
        volatile DownloadEngine.ResumeState lastState;
        volatile long maxSpeed;
        public void onProbed(DownloadEngine.ProbeInfo p) {}
        public void onProgress(long d, long t, long s, int c) { maxSpeed = Math.max(maxSpeed, s); }
        public void onCheckpoint(DownloadEngine.ResumeState s) { lastState = s; }
        public void onCompleted(long total) { outcome = "completed"; done.countDown(); }
        public void onPaused(DownloadEngine.ResumeState s) { lastState = s; outcome = "paused"; done.countDown(); }
        public void onFailed(String e, boolean fatal) { outcome = "failed"; error = e; done.countDown(); }
    }

    public static void main(String[] args) throws Exception {
        DATA = new byte[8 * 1024 * 1024 + 12345];
        new Random(42).nextBytes(DATA);
        if (Boolean.getBoolean("prism.test.http")) startServer();
        else System.out.println("Using in-process range transport (set -Dprism.test.http=true for real HTTP server)");
        Path dir = Files.createTempDirectory("prism-test");
        int failures = 0;
        failures += testMulti(dir);
        failures += testPauseResume(dir);
        failures += testRestartResume(dir);
        failures += testSpeedLimit(dir);
        failures += testNoRange(dir);
        if (server != null) server.stop(0);
        System.out.println(failures == 0 ? "ALL TESTS PASSED" : failures + " TEST(S) FAILED");
        System.exit(failures == 0 ? 0 : 1);
    }

    static void startServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/file.bin", ex -> {
            try {
                ex.getResponseHeaders().set("ETag", "\"v1\"");
                ex.getResponseHeaders().set("Content-Disposition", "attachment; filename=\"file.bin\"");
                String range = ex.getRequestHeaders().getFirst("Range");
                String ifRange = ex.getRequestHeaders().getFirst("If-Range");
                if (range != null && (ifRange == null || ifRange.equals("\"v1\""))) {
                    String spec = range.substring("bytes=".length());
                    String[] parts = spec.split("-", -1);
                    long start = Long.parseLong(parts[0]);
                    long end = parts[1].isEmpty() ? DATA.length - 1
                            : Math.min(Long.parseLong(parts[1]), DATA.length - 1);
                    if (start >= DATA.length) { ex.sendResponseHeaders(416, -1); return; }
                    int len = (int) (end - start + 1);
                    ex.getResponseHeaders().set("Content-Range",
                            "bytes " + start + "-" + end + "/" + DATA.length);
                    ex.sendResponseHeaders(206, len);
                    try (OutputStream os = ex.getResponseBody()) {
                        // slight throttle so pause/speed tests are meaningful
                        int off = (int) start, left = len;
                        while (left > 0) {
                            int chunk = Math.min(left, 64 * 1024);
                            os.write(DATA, off, chunk);
                            off += chunk; left -= chunk;
                            Thread.sleep(2);
                        }
                    }
                } else {
                    ex.sendResponseHeaders(200, DATA.length);
                    try (OutputStream os = ex.getResponseBody()) { os.write(DATA); }
                }
            } catch (Exception ignored) {
            } finally { ex.close(); }
        });
        server.createContext("/norange.bin", ex -> {
            try {
                ex.getResponseHeaders().set("Content-Disposition", "attachment; filename=\"norange.bin\"");
                ex.sendResponseHeaders(200, DATA.length);
                try (OutputStream os = ex.getResponseBody()) { os.write(DATA); }
            } catch (Exception ignored) {
            } finally { ex.close(); }
        });
        server.setExecutor(Executors.newCachedThreadPool());
        server.start();
        port = server.getAddress().getPort();
    }

    static String url(String path) {
        return Boolean.getBoolean("prism.test.http")
            ? "http://127.0.0.1:" + port + path
            : "http://test.local" + path;
    }

    /** In-process range-capable transport with the same semantics as the
     *  HTTP server below (206/Content-Range/ETag/If-Range, throttled body). */
    static DownloadEngine.Transport transport() {
        if (Boolean.getBoolean("prism.test.http")) return null; // real HttpURLConnection
        return (url, headers) -> {
            DownloadEngine.Response r = new DownloadEngine.Response();
            boolean noRange = url.contains("norange");
            r.headers.put("ETag", "\"v1\"");
            r.headers.put("Content-Disposition",
                    "attachment; filename=\"" + (noRange ? "norange.bin" : "file.bin") + "\"");
            String range = headers.get("Range");
            String ifRange = headers.get("If-Range");
            if (!noRange && range != null && (ifRange == null || ifRange.equals("\"v1\""))) {
                String spec = range.substring("bytes=".length());
                String[] parts = spec.split("-", -1);
                long start = Long.parseLong(parts[0]);
                long end = parts[1].isEmpty() ? DATA.length - 1
                        : Math.min(Long.parseLong(parts[1]), DATA.length - 1);
                if (start >= DATA.length) { r.code = 416; r.body = new ByteArrayInputStream(new byte[0]); return r; }
                int len = (int) (end - start + 1);
                r.code = 206;
                r.headers.put("Content-Range", "bytes " + start + "-" + end + "/" + DATA.length);
                r.headers.put("Content-Length", String.valueOf(len));
                r.body = new ThrottledInputStream(DATA, (int) start, len);
            } else {
                r.code = 200;
                r.headers.put("Content-Length", String.valueOf(DATA.length));
                r.body = new ThrottledInputStream(DATA, 0, DATA.length);
            }
            return r;
        };
    }

    static final class ThrottledInputStream extends InputStream {
        private final byte[] data; private int pos; private final int end;
        ThrottledInputStream(byte[] data, int off, int len) {
            this.data = data; this.pos = off; this.end = off + len;
        }
        @Override public int read() { return pos < end ? data[pos++] & 0xff : -1; }
        @Override public int read(byte[] b, int off, int len) {
            if (pos >= end) return -1;
            int n = Math.min(len, Math.min(end - pos, 64 * 1024));
            System.arraycopy(data, pos, b, off, n);
            pos += n;
            try { Thread.sleep(2); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            return n;
        }
    }

    static String sha256(Path p) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        md.update(Files.readAllBytes(p));
        return Base64.getEncoder().encodeToString(md.digest());
    }
    static String sha256Data() throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        md.update(DATA);
        return Base64.getEncoder().encodeToString(md.digest());
    }

    static int check(String name, boolean ok, String detail) {
        System.out.println((ok ? "PASS " : "FAIL ") + name + " " + detail);
        return ok ? 0 : 1;
    }

    static int testMulti(Path dir) throws Exception {
        Path out = dir.resolve("multi.bin");
        Result r = new Result();
        DownloadEngine.Request req = new DownloadEngine.Request();
        req.url = url("/file.bin"); req.transport = transport(); req.connections = 8;
        DownloadEngine e = new DownloadEngine(req, new FileSink(out), r);
        e.start();
        r.done.await(60, TimeUnit.SECONDS);
        boolean ok = r.outcome.equals("completed") && sha256(out).equals(sha256Data());
        return check("multi-connection sha256", ok, "outcome=" + r.outcome + " err=" + r.error);
    }

    static int testPauseResume(Path dir) throws Exception {
        Path out = dir.resolve("pause.bin");
        Result r1 = new Result();
        DownloadEngine.Request req = new DownloadEngine.Request();
        req.url = url("/file.bin"); req.transport = transport(); req.connections = 4; req.speedLimit = 2 * 1024 * 1024;
        DownloadEngine e = new DownloadEngine(req, new FileSink(out), r1);
        e.start();
        Thread.sleep(700);
        e.pause();
        r1.done.await(30, TimeUnit.SECONDS);
        boolean pausedOk = r1.outcome.equals("paused") && r1.lastState != null
                && !r1.lastState.segments.isEmpty();
        Result r2 = new Result();
        DownloadEngine.Request req2 = new DownloadEngine.Request();
        req2.url = url("/file.bin"); req2.transport = transport(); req2.connections = 4; req2.resume = r1.lastState;
        DownloadEngine e2 = new DownloadEngine(req2, new FileSink(out), r2);
        e2.start();
        r2.done.await(60, TimeUnit.SECONDS);
        boolean ok = pausedOk && r2.outcome.equals("completed") && sha256(out).equals(sha256Data());
        return check("pause+resume sha256", ok,
                "paused=" + r1.outcome + " resumed=" + r2.outcome + " err=" + r2.error);
    }

    static int testRestartResume(Path dir) throws Exception {
        Path out = dir.resolve("restart.bin");
        Path stateFile = dir.resolve("restart.state");
        Result r1 = new Result();
        DownloadEngine.Request req = new DownloadEngine.Request();
        req.url = url("/file.bin"); req.transport = transport(); req.connections = 4; req.speedLimit = 2 * 1024 * 1024;
        DownloadEngine e = new DownloadEngine(req, new FileSink(out), r1);
        e.start();
        Thread.sleep(700);
        e.pause(); // simulate process death after checkpoint persisted
        r1.done.await(30, TimeUnit.SECONDS);
        // Persist like SQLite would, then rebuild state purely from the file.
        DownloadEngine.ResumeState s = r1.lastState;
        Properties p = new Properties();
        p.setProperty("etag", s.etag == null ? "" : s.etag);
        p.setProperty("total", String.valueOf(s.totalSize));
        p.setProperty("segments", s.serializeSegments());
        try (OutputStream os = Files.newOutputStream(stateFile)) { p.store(os, "prism"); }

        Properties loaded = new Properties();
        try (InputStream in = Files.newInputStream(stateFile)) { loaded.load(in); }
        DownloadEngine.ResumeState resumed = new DownloadEngine.ResumeState();
        resumed.etag = loaded.getProperty("etag");
        resumed.totalSize = Long.parseLong(loaded.getProperty("total"));
        resumed.segments = DownloadEngine.ResumeState.parseSegments(loaded.getProperty("segments"));
        resumed.resumable = true;

        Result r2 = new Result();
        DownloadEngine.Request req2 = new DownloadEngine.Request();
        req2.url = url("/file.bin"); req2.transport = transport(); req2.connections = 4; req2.resume = resumed;
        DownloadEngine e2 = new DownloadEngine(req2, new FileSink(out), r2);
        e2.start();
        r2.done.await(60, TimeUnit.SECONDS);
        boolean ok = r2.outcome.equals("completed") && sha256(out).equals(sha256Data());
        return check("restart-resume from persisted state sha256", ok,
                "outcome=" + r2.outcome + " err=" + r2.error);
    }

    static int testSpeedLimit(Path dir) throws Exception {
        Path out = dir.resolve("speed.bin");
        Result r = new Result();
        DownloadEngine.Request req = new DownloadEngine.Request();
        req.url = url("/file.bin"); req.transport = transport(); req.connections = 4;
        req.speedLimit = 1024 * 1024; // 1 MiB/s for ~8 MiB => at least ~6 s
        DownloadEngine e = new DownloadEngine(req, new FileSink(out), r);
        long t0 = System.currentTimeMillis();
        e.start();
        r.done.await(90, TimeUnit.SECONDS);
        long elapsed = System.currentTimeMillis() - t0;
        boolean ok = r.outcome.equals("completed") && elapsed >= 5000
                && sha256(out).equals(sha256Data());
        return check("speed limit honoured", ok,
                "elapsedMs=" + elapsed + " outcome=" + r.outcome);
    }

    static int testNoRange(Path dir) throws Exception {
        Path out = dir.resolve("norange.bin");
        Result r = new Result();
        DownloadEngine.Request req = new DownloadEngine.Request();
        req.url = url("/norange.bin"); req.transport = transport(); req.connections = 8;
        DownloadEngine e = new DownloadEngine(req, new FileSink(out), r);
        e.start();
        r.done.await(60, TimeUnit.SECONDS);
        boolean ok = r.outcome.equals("completed") && sha256(out).equals(sha256Data());
        return check("no-range single-connection sha256", ok,
                "outcome=" + r.outcome + " err=" + r.error);
    }
}
