import com.sepehr.prism.engine.*;
import com.sepehr.prism.proto.*;
import com.sepehr.prism.service.ResumeControl;
import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

/**
 * Pause -> resume regression tests (device report: download works, tap
 * Pause, tap Resume, it won't download again). In-process fake transport
 * (this VM blocks Java sockets), mirroring Manager's behaviour: a brand
 * new engine per start, resume state round-tripped through SQLite-shaped
 * values (null validators come back as empty strings from Db.read).
 */
public class PauseResumeTest {
    static int failures = 0;
    static void check(String name, boolean ok, String detail) {
        System.out.println((ok ? "PASS " : "FAIL ") + name
                + (detail == null || detail.isEmpty() ? "" : " — " + detail));
        if (!ok) failures++;
    }

    // ------------------------------------------------------------ fakes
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
        public void onProbed(DownloadEngine.ProbeInfo p) {}
        public void onProgress(long d, long t, long s, int c) {}
        public void onCheckpoint(DownloadEngine.ResumeState s) { lastState = s; }
        public void onCompleted(long total) { outcome = "completed"; done.countDown(); }
        public void onPaused(DownloadEngine.ResumeState s) {
            lastState = s; outcome = "paused"; done.countDown();
        }
        public void onFailed(String e, boolean fatal) {
            outcome = "failed"; error = e; done.countDown();
        }
        boolean await(long sec) throws InterruptedException {
            return done.await(sec, TimeUnit.SECONDS);
        }
    }

    /** Range server with configurable validators and strict If-Range
     *  semantics (a validator that does not match — including an empty
     *  one — gets a 200 full body, per RFC 9110). */
    static final class FakeServer implements DownloadEngine.Transport {
        volatile byte[] data;
        volatile String etag, lastModified;
        volatile boolean range = true, strictIfRange = true;
        volatile boolean blockBody;
        volatile CountDownLatch probeBlock, probeEntered, bodyEntered;
        volatile boolean probeFail;
        final AtomicLong served = new AtomicLong();
        final List<String> ifRangeSeen = Collections.synchronizedList(new ArrayList<>());

        FakeServer(byte[] data) { this.data = data; }

        @Override public DownloadEngine.Response open(String url,
                Map<String, String> headers) throws IOException {
            String rangeHdr = headers.get("Range");
            String ifRange = headers.get("If-Range");
            if (headers.containsKey("If-Range")) ifRangeSeen.add(ifRange);
            boolean probe = "bytes=0-0".equals(rangeHdr);
            if (probe && probeBlock != null) {
                if (probeEntered != null) probeEntered.countDown();
                try { probeBlock.await(15, TimeUnit.SECONDS); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                if (probeFail) throw new IOException("probe connection reset");
            }
            DownloadEngine.Response r = new DownloadEngine.Response();
            if (etag != null) r.headers.put("ETag", etag);
            if (lastModified != null) r.headers.put("Last-Modified", lastModified);
            boolean ifRangeOk = !strictIfRange || ifRange == null
                    || ifRange.equals(etag) || ifRange.equals(lastModified);
            if (range && rangeHdr != null && ifRangeOk) {
                String spec = rangeHdr.substring("bytes=".length());
                String[] parts = spec.split("-", -1);
                long start = Long.parseLong(parts[0]);
                long end = parts[1].isEmpty() ? data.length - 1
                        : Math.min(Long.parseLong(parts[1]), data.length - 1);
                if (start >= data.length) {
                    r.code = 416; r.body = new ByteArrayInputStream(new byte[0]);
                    return r;
                }
                int len = (int) (end - start + 1);
                r.code = 206;
                r.headers.put("Content-Range",
                        "bytes " + start + "-" + end + "/" + data.length);
                r.headers.put("Content-Length", String.valueOf(len));
                r.body = body((int) start, len, probe);
            } else {
                r.code = 200;
                r.headers.put("Content-Length", String.valueOf(data.length));
                r.body = body(0, data.length, probe);
            }
            return r;
        }

        private InputStream body(int off, int len, boolean probe) {
            if (blockBody && !probe) return new BlockingStream(bodyEntered);
            return new ServedStream(data, off, len, served);
        }
    }

    static final class ServedStream extends InputStream {
        private final byte[] data; private int pos; private final int end;
        private final AtomicLong served;
        ServedStream(byte[] d, int off, int len, AtomicLong served) {
            data = d; pos = off; end = off + len; this.served = served;
        }
        @Override public int read() {
            if (pos >= end) return -1;
            served.incrementAndGet();
            return data[pos++] & 0xff;
        }
        @Override public int read(byte[] b, int off, int len) {
            if (pos >= end) return -1;
            int n = Math.min(len, Math.min(end - pos, 64 * 1024));
            System.arraycopy(data, pos, b, off, n);
            pos += n; served.addAndGet(n);
            try { Thread.sleep(2); }
            catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            return n;
        }
    }

    /** Body whose read blocks until the stream is closed (stalled server). */
    static final class BlockingStream extends InputStream {
        private final CountDownLatch entered, released = new CountDownLatch(1);
        volatile boolean closed;
        BlockingStream(CountDownLatch entered) { this.entered = entered; }
        @Override public int read() throws IOException {
            byte[] one = new byte[1];
            int n = read(one, 0, 1);
            return n < 0 ? -1 : one[0] & 0xff;
        }
        @Override public int read(byte[] b, int off, int len) throws IOException {
            if (entered != null) entered.countDown();
            try { released.await(60, TimeUnit.SECONDS); }
            catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            if (closed) throw new IOException("stream closed");
            return -1;
        }
        @Override public void close() { closed = true; released.countDown(); }
    }

    static final class Run {
        DownloadEngine engine; Result result;
    }

    static Run start(FakeServer server, Path out,
                     DownloadEngine.ResumeState resume, int conns,
                     long speedLimit) throws IOException {
        DownloadEngine.Request req = new DownloadEngine.Request();
        req.url = "http://test.local/file.bin";
        req.transport = server;
        req.connections = conns;
        req.speedLimit = speedLimit;
        req.resume = resume;
        Run run = new Run();
        run.result = new Result();
        run.engine = new DownloadEngine(req, new FileSink(out), run.result);
        run.engine.start();
        return run;
    }

    /** Manager + Db round-trip: persisted row read back (null -> ""). */
    static DownloadEngine.ResumeState dbRoundTrip(DownloadEngine.ResumeState s) {
        DownloadEngine.ResumeState r = new DownloadEngine.ResumeState();
        r.finalUrl = s.finalUrl == null ? "" : s.finalUrl;
        r.etag = s.etag == null ? "" : s.etag;
        r.lastModified = s.lastModified == null ? "" : s.lastModified;
        r.fileName = s.fileName;
        r.totalSize = s.totalSize;
        r.resumable = s.resumable;
        r.segments = DownloadEngine.ResumeState.parseSegments(s.serializeSegments());
        return r;
    }

    static byte[] data(int size, int seed) {
        byte[] d = new byte[size];
        new Random(seed).nextBytes(d);
        return d;
    }

    static boolean identical(Path out, byte[] expected) throws IOException {
        return Arrays.equals(Files.readAllBytes(out), expected);
    }

    /** Start, let it download a bit, pause, return the paused run. */
    static Run pauseMid(FakeServer server, Path out) throws Exception {
        Run run = start(server, out, null, 4, 2 * 1024 * 1024);
        Thread.sleep(600);
        run.engine.pause();
        run.result.await(15);
        return run;
    }

    public static void main(String[] args) throws Exception {
        Path dir = Files.createTempDirectory("prism-pause-resume");
        testPauseMidResume(dir);
        testResumeEmptyValidators(dir);
        testEtagAppearsOnResume(dir);
        testPauseDuringConnectingProbeFails(dir);
        testRapidCycles(dir);
        testNoRangePauseResume(dir);
        testEtagChange(dir);
        testRateLimiterSmallRate();
        testPauseWhileThrottled(dir);
        testPauseInterruptsBlockedRead(dir);
        testHlsSinkClosed(dir);
        testResumeControl();
        System.out.println(failures == 0 ? "ALL PAUSE/RESUME TESTS PASSED"
                : failures + " PAUSE/RESUME TEST(S) FAILED");
        System.exit(failures == 0 ? 0 : 1);
    }

    static void testPauseMidResume(Path dir) throws Exception {
        byte[] data = data(6 * 1024 * 1024 + 999, 1);
        FakeServer server = new FakeServer(data);
        server.etag = "\"v1\"";
        Path out = dir.resolve("mid.bin");
        Run r1 = pauseMid(server, out);
        Run r2 = start(server, out, dbRoundTrip(r1.result.lastState), 4, 0);
        boolean done = r2.result.await(30);
        check("pause mid-download -> resume byte-identical",
                r1.result.outcome.equals("paused") && done
                        && r2.result.outcome.equals("completed")
                        && identical(out, data),
                "paused=" + r1.result.outcome + " resumed=" + r2.result.outcome
                        + " err=" + r2.result.error);
    }

    static void testResumeEmptyValidators(Path dir) throws Exception {
        // Server sends Last-Modified but no ETag (common CDN/file host).
        // Db.read turns the missing ETag into "" — resume must not send
        // If-Range: "" (strict servers answer 200 = restart from zero,
        // single connection) and must actually continue from segments.
        byte[] data = data(6 * 1024 * 1024 + 999, 2);
        FakeServer server = new FakeServer(data);
        server.lastModified = "Wed, 01 Jan 2026 00:00:00 GMT";
        Path out = dir.resolve("empty-validators.bin");
        Run r1 = pauseMid(server, out);
        server.served.set(0);
        server.ifRangeSeen.clear();
        Run r2 = start(server, out, dbRoundTrip(r1.result.lastState), 4, 0);
        boolean done = r2.result.await(30);
        check("resume with empty-string etag continues from checkpoint",
                done && r2.result.outcome.equals("completed")
                        && identical(out, data)
                        && server.served.get() < data.length * 3L / 4
                        && !server.ifRangeSeen.contains(""),
                "outcome=" + r2.result.outcome + " servedOnResume="
                        + server.served.get() + "/" + data.length
                        + " ifRange=" + server.ifRangeSeen);
    }

    static void testEtagAppearsOnResume(Path dir) throws Exception {
        // No validators at all on first run; CDN node on resume sends an
        // ETag. Same file, same size: resume must continue, not restart.
        byte[] data = data(6 * 1024 * 1024 + 999, 3);
        FakeServer server = new FakeServer(data);
        Path out = dir.resolve("etag-appears.bin");
        Run r1 = pauseMid(server, out);
        server.etag = "\"cdn-node-7\"";
        server.served.set(0);
        Run r2 = start(server, out, dbRoundTrip(r1.result.lastState), 4, 0);
        boolean done = r2.result.await(30);
        check("etag appearing on resume still continues from checkpoint",
                done && r2.result.outcome.equals("completed")
                        && identical(out, data)
                        && server.served.get() < data.length * 3L / 4,
                "outcome=" + r2.result.outcome + " servedOnResume="
                        + server.served.get() + "/" + data.length);
    }

    static void testPauseDuringConnectingProbeFails(Path dir) throws Exception {
        // Resume tap, then Pause while still connecting, and the probe
        // connection dies: the checkpoint must survive for the next resume.
        byte[] data = data(6 * 1024 * 1024 + 999, 4);
        FakeServer server = new FakeServer(data);
        server.etag = "\"v1\"";
        Path out = dir.resolve("connecting.bin");
        Run r1 = pauseMid(server, out);
        DownloadEngine.ResumeState checkpoint = dbRoundTrip(r1.result.lastState);
        String segmentsBefore = checkpoint.serializeSegments();

        server.probeEntered = new CountDownLatch(1);
        server.probeBlock = new CountDownLatch(1);
        server.probeFail = true;
        Run r2 = start(server, out, checkpoint, 4, 0);
        server.probeEntered.await(10, TimeUnit.SECONDS);
        r2.engine.pause();
        server.probeBlock.countDown();
        boolean done = r2.result.await(15);
        server.probeBlock = null;
        server.probeFail = false;
        String segmentsAfter = r2.result.lastState == null ? "<null>"
                : r2.result.lastState.serializeSegments();
        check("pause during connecting (probe dies) keeps checkpoint",
                done && r2.result.outcome.equals("paused")
                        && segmentsAfter.equals(segmentsBefore),
                "outcome=" + r2.result.outcome + " segmentsBefore="
                        + segmentsBefore + " after=" + segmentsAfter);

        Run r3 = start(server, out,
                dbRoundTrip(r2.result.lastState), 4, 0);
        boolean done3 = r3.result.await(30);
        check("resume after connecting-pause completes byte-identical",
                done3 && r3.result.outcome.equals("completed")
                        && identical(out, data),
                "outcome=" + r3.result.outcome + " err=" + r3.result.error);
    }

    static void testRapidCycles(Path dir) throws Exception {
        byte[] data = data(24 * 1024 * 1024 + 123, 5);
        FakeServer server = new FakeServer(data);
        server.etag = "\"v1\"";
        Path out = dir.resolve("rapid.bin");
        DownloadEngine.ResumeState state = null;
        boolean ok = true;
        StringBuilder outcomes = new StringBuilder();
        for (int i = 0; i < 5; i++) {
            Run run = start(server, out, state, 4, 3 * 1024 * 1024);
            Thread.sleep(250);
            run.engine.pause();
            if (!run.result.await(15)
                    || !run.result.outcome.equals("paused")) ok = false;
            outcomes.append(run.result.outcome)
                    .append(run.result.error.isEmpty() ? "" : "(" + run.result.error + ")")
                    .append(' ');
            if (run.result.lastState == null) { ok = false; break; }
            state = dbRoundTrip(run.result.lastState);
        }
        Run last = start(server, out, state, 4, 0);
        boolean done = last.result.await(30);
        check("rapid pause/resume cycles byte-identical",
                ok && done && last.result.outcome.equals("completed")
                        && identical(out, data),
                "cycles=" + outcomes + "outcome=" + last.result.outcome
                        + " err=" + last.result.error);
    }

    static void testNoRangePauseResume(Path dir) throws Exception {
        byte[] data = data(4 * 1024 * 1024 + 77, 6);
        FakeServer server = new FakeServer(data);
        server.range = false;
        Path out = dir.resolve("norange.bin");
        Run r1 = start(server, out, null, 4, 2 * 1024 * 1024);
        Thread.sleep(500);
        r1.engine.pause();
        r1.result.await(15);
        Run r2 = start(server, out, dbRoundTrip(r1.result.lastState), 4, 0);
        boolean done = r2.result.await(30);
        check("no-Range server pause -> resume byte-identical",
                r1.result.outcome.equals("paused") && done
                        && r2.result.outcome.equals("completed")
                        && identical(out, data),
                "paused=" + r1.result.outcome + " resumed="
                        + r2.result.outcome + " err=" + r2.result.error);
    }

    static void testEtagChange(Path dir) throws Exception {
        byte[] v1 = data(4 * 1024 * 1024 + 55, 7);
        byte[] v2 = data(4 * 1024 * 1024 + 55, 8); // same size, new bytes
        FakeServer server = new FakeServer(v1);
        server.etag = "\"v1\"";
        Path out = dir.resolve("etag-change.bin");
        Run r1 = pauseMid(server, out);
        server.data = v2;
        server.etag = "\"v2\"";
        Run r2 = start(server, out, dbRoundTrip(r1.result.lastState), 4, 0);
        boolean done = r2.result.await(30);
        check("etag change on resume restarts clean (new bytes)",
                done && r2.result.outcome.equals("completed")
                        && identical(out, v2),
                "outcome=" + r2.result.outcome + " err=" + r2.result.error);
    }

    static void testRateLimiterSmallRate() throws Exception {
        // A speed limit below the 16 KiB acquire slice must not deadlock:
        // tokens capped at the rate can never reach the slice size.
        RateLimiter limiter = new RateLimiter(4096);
        Thread t = new Thread(() -> limiter.acquire(16 * 1024));
        t.setDaemon(true);
        long t0 = System.currentTimeMillis();
        t.start();
        t.join(6000);
        check("rate limiter below slice size does not deadlock",
                !t.isAlive(),
                "elapsedMs=" + (System.currentTimeMillis() - t0));
    }

    static void testPauseWhileThrottled(Path dir) throws Exception {
        byte[] data = data(2 * 1024 * 1024, 9);
        FakeServer server = new FakeServer(data);
        server.etag = "\"v1\"";
        Path out = dir.resolve("throttled.bin");
        Run run = start(server, out, null, 1, 4096); // 4 KiB/s limit
        Thread.sleep(800);
        run.engine.pause();
        boolean done = run.result.await(6);
        check("pause lands while worker is throttled at a tiny limit",
                done && run.result.outcome.equals("paused"),
                "outcome=" + run.result.outcome);
    }

    static void testPauseInterruptsBlockedRead(Path dir) throws Exception {
        // Server stalls mid-body: Pause must land promptly (close the
        // connection), not after the 30 s read timeout — otherwise the
        // engine is still "running" when the user taps Resume and that
        // tap is dropped.
        byte[] data = data(4 * 1024 * 1024, 10);
        FakeServer server = new FakeServer(data);
        server.etag = "\"v1\"";
        server.blockBody = true;
        server.bodyEntered = new CountDownLatch(1);
        Path out = dir.resolve("blocked.bin");
        Run run = start(server, out, null, 1, 0);
        server.bodyEntered.await(10, TimeUnit.SECONDS);
        long t0 = System.currentTimeMillis();
        run.engine.pause();
        boolean done = run.result.await(6);
        check("pause interrupts a blocked body read promptly",
                done && run.result.outcome.equals("paused"),
                "outcome=" + run.result.outcome + " elapsedMs="
                        + (System.currentTimeMillis() - t0));
    }

    static void testHlsSinkClosed(Path dir) throws Exception {
        // Proto runners own their sink (Manager opens a fresh one per
        // start): it must be closed when the runner stops, or every
        // pause/resume leaks a MediaStore/SAF file descriptor.
        Map<String, byte[]> files = new HashMap<>();
        String playlist = "#EXTM3U\n#EXT-X-TARGETDURATION:2\n"
                + "#EXTINF:2,\nseg0.ts\n#EXTINF:2,\nseg1.ts\n#EXT-X-ENDLIST\n";
        files.put("https://ex.com/m.m3u8",
                playlist.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        files.put("https://ex.com/seg0.ts", data(1000, 11));
        files.put("https://ex.com/seg1.ts", data(1000, 12));
        Proto.Fetcher fetcher = (url, headers, rangeStart, rangeEnd) -> {
            Proto.FetchResult r = new Proto.FetchResult();
            byte[] body = files.get(url);
            r.code = body == null ? 404 : 200;
            r.finalUrl = url;
            r.body = new ByteArrayInputStream(body == null ? new byte[0] : body);
            return r;
        };
        final boolean[] closed = {false};
        final String[] outcome = {"none"};
        Sink sink = new Sink() {
            byte[] buf = new byte[0];
            public synchronized void writeAt(long off, byte[] b, int o, int l) {
                if (off + l > buf.length) buf = Arrays.copyOf(buf, (int) (off + l));
                System.arraycopy(b, o, buf, (int) off, l);
            }
            public synchronized void setLength(long len) {
                buf = Arrays.copyOf(buf, (int) len);
            }
            public synchronized long length() { return buf.length; }
            public synchronized void sync() {}
            public synchronized void close() { closed[0] = true; }
        };
        Proto.Events events = new Proto.Events() {
            public void onProbed(long t, boolean r) {}
            public void onProgress(long d, long t, long s, int c, long u) {}
            public void onCheckpoint(String s) {}
            public void onCompleted(long t) { outcome[0] = "completed"; }
            public void onPaused(String s) { outcome[0] = "paused"; }
            public void onFailed(String e) { outcome[0] = "failed:" + e; }
            public void onStopped() {}
        };
        Hls.Runner runner = new Hls.Runner("https://ex.com/m.m3u8", fetcher,
                sink, null, 2, 0, null, 1080, -1, false, "", events);
        runner.start();
        runner.join(15_000);
        check("hls runner closes its sink when it stops",
                outcome[0].equals("completed") && closed[0],
                "outcome=" + outcome[0] + " sinkClosed=" + closed[0]);
    }

    /** Manager intent bookkeeping: the lost-resume / double-start races. */
    static void testResumeControl() {
        ResumeControl c = new ResumeControl();
        // Resume tapped while the old run winds down: remembered, and
        // consumed exactly once by the terminal callback.
        check("resume while winding down is remembered",
                c.onResume(1, true, true) == ResumeControl.Resume.AFTER_PAUSE
                        && c.hasPendingResume(1), "");
        check("pending resume consumed once",
                c.consumePendingResume(1) && !c.consumePendingResume(1), "");
        // Explicit pause after that beats the remembered resume.
        c.onResume(1, true, true);
        c.onPause(1);
        check("pause beats remembered resume", !c.hasPendingResume(1), "");
        // Already downloading, not pausing: no-op, nothing remembered.
        check("resume while downloading is a no-op",
                c.onResume(2, true, false)
                        == ResumeControl.Resume.ALREADY_RUNNING
                        && !c.hasPendingResume(2), "");
        // Resume during async "connecting": undo pause, no second start.
        check("start slot claimed once",
                c.markStarting(3) && !c.markStarting(3), "");
        check("resume during connecting unpauses the same start",
                c.onResume(3, false, false)
                        == ResumeControl.Resume.UNPAUSE_STARTING
                        && c.hasPendingResume(3), "");
        c.clearStarting(3);
        check("resume after start finished queues normally",
                c.onResume(3, false, false) == ResumeControl.Resume.START, "");
        // Trash/delete forgets intent.
        c.onResume(4, true, true);
        c.clear(4);
        check("clear forgets remembered resume", !c.hasPendingResume(4), "");
    }
}
