import com.sepehr.prism.core.*;
import com.sepehr.prism.data.Models;
import com.sepehr.prism.engine.*;
import com.sepehr.prism.media.Archive;
import com.sepehr.prism.proto.*;
import com.sepehr.prism.send.LocalSend;
import com.sun.net.httpserver.*;
import java.io.*;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

/** Regression tests for bugs and performance issues fixed during the full codebase audit. */
public class V130Test {
    static int passed, failed;

    static void check(String name, boolean cond) {
        if (cond) {
            passed++;
        } else {
            failed++;
            System.out.println("FAIL: " + name);
        }
    }

    static void checkThrows(String name, Class<? extends Throwable> expected, ThrowingRunnable r) {
        try {
            r.run();
            failed++;
            System.out.println("FAIL (no throw): " + name);
        } catch (Throwable t) {
            if (expected.isInstance(t)) {
                passed++;
            } else {
                failed++;
                System.out.println("FAIL (wrong throw " + t.getClass().getSimpleName() + ": " + t.getMessage() + "): " + name);
            }
        }
    }

    @FunctionalInterface
    interface ThrowingRunnable {
        void run() throws Throwable;
    }

    static final class MemSink implements Sink {
        final byte[] buf;
        long len;
        MemSink(int cap) { buf = new byte[cap]; }
        public synchronized void writeAt(long off, byte[] b, int o, int l) {
            System.arraycopy(b, o, buf, (int) off, l);
            len = Math.max(len, off + l);
        }
        public synchronized void setLength(long l) { len = l; }
        public synchronized long length() { return len; }
        public void sync() {}
        public void close() {}
    }

    static void testBencode() {
        StringBuilder deep = new StringBuilder();
        for (int i = 0; i < 80; i++) deep.append('l');
        for (int i = 0; i < 80; i++) deep.append('e');
        checkThrows("bencode deep nesting rejected", IOException.class,
                () -> Bencode.decode(deep.toString().getBytes(StandardCharsets.US_ASCII)));
        checkThrows("bencode negative/overflow length rejected", IOException.class,
                () -> Bencode.decode("999999999999:abc".getBytes(StandardCharsets.US_ASCII)));
        checkThrows("bencode int overflow length rejected", IOException.class,
                () -> Bencode.decode("2147483647:abc".getBytes(StandardCharsets.US_ASCII)));
    }

    static void testTorrent() throws Exception {
        // Build minimal torrent with announce-list containing 2 tiers
        Map<String, Object> info = new LinkedHashMap<>();
        info.put("name", "demo.bin".getBytes(StandardCharsets.UTF_8));
        info.put("length", 10L);
        info.put("piece length", 16384L);
        info.put("pieces", new byte[20]);
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("info", info);
        List<Object> tiers = new ArrayList<>();
        tiers.add(Collections.singletonList("http://t1.example/a".getBytes(StandardCharsets.UTF_8)));
        tiers.add(Collections.singletonList("http://t2.example/a".getBytes(StandardCharsets.UTF_8)));
        root.put("announce-list", tiers);
        Torrent.Meta meta = Torrent.parse(Bencode.encode(root));
        List<String> trackers = meta.trackers();
        check("torrent announce-list parses both tiers",
                trackers.contains("http://t1.example/a")
                        && trackers.contains("http://t2.example/a"));

        // Invalid magnet URI throws IOException, not IllegalArgumentException
        checkThrows("torrent invalid magnet hex throws IOException", IOException.class,
                () -> Torrent.parseMagnet("magnet:?xt=urn:btih:ZZZZZZZZZZZZZZZZZZZZZZZZZZZZZZZZZZZZZZZZ"));
        checkThrows("torrent invalid magnet percent-encoding throws IOException", IOException.class,
                () -> Torrent.parseMagnet("magnet:?xt=urn:btih:0123456789abcdef0123456789abcdef01234567&dn=%ZZ"));

        // Negative file length rejected
        Map<String, Object> badInfo = new LinkedHashMap<>();
        badInfo.put("name", "bad.bin".getBytes(StandardCharsets.UTF_8));
        badInfo.put("length", -5L);
        badInfo.put("piece length", 16384L);
        badInfo.put("pieces", new byte[20]);
        checkThrows("torrent negative length rejected", IOException.class,
                () -> Torrent.parseInfo(Bencode.encode(badInfo)));

        // Bitfield bounds checks
        byte[] bf = Torrent.newBitfield(8);
        Torrent.setPiece(bf, -1);
        Torrent.setPiece(bf, 99);
        Torrent.clearPiece(bf, -1);
        Torrent.clearPiece(bf, 99);
        check("torrent bitfield oob safe", !Torrent.hasPiece(bf, -1) && !Torrent.hasPiece(bf, 99));
        Torrent.setPiece(bf, 3);
        check("torrent bitfield in-bounds works", Torrent.hasPiece(bf, 3));
        Torrent.clearPiece(bf, 3);
        check("torrent bitfield clear works", !Torrent.hasPiece(bf, 3));
    }

    static void testJson() {
        long big = 9007199254740993L; // 2^53 + 1 — loses precision if converted to double
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", big);
        m.put("nan", Double.NaN);
        m.put("inf", Double.POSITIVE_INFINITY);
        m.put("ninf", Double.NEGATIVE_INFINITY);
        String encoded = Json.write(m);
        check("json writes exact long", encoded.contains("9007199254740993"));
        check("json writes null for NaN/Inf",
                !encoded.contains("NaN") && !encoded.contains("Infinity"));
        Map<String, Object> decoded = Json.parseObject(encoded);
        check("json parses exact long", Json.num(decoded, "id", 0) == big);
        check("json parses null for NaN", decoded.get("nan") == null);
    }

    static void testBatch() {
        checkThrows("batch exponential overflow rejected", Batch.BatchException.class,
                () -> Batch.expand("https://example.com/[000-999]/[000-999]/[000-999].bin"));
    }

    static void testSchedule() {
        Calendar cal = Calendar.getInstance();
        cal.set(Calendar.MILLISECOND, 0);
        long now = cal.getTimeInMillis();
        Calendar future = (Calendar) cal.clone();
        future.add(Calendar.DAY_OF_MONTH, 45);
        Schedule s = new Schedule();
        s.enabled = true;
        s.startTime = "09:30";
        s.onceDate = String.format(Locale.ROOT, "%04d-%02d-%02d",
                future.get(Calendar.YEAR),
                future.get(Calendar.MONTH) + 1,
                future.get(Calendar.DAY_OF_MONTH));
        long next = s.nextStart(now);
        future.set(Calendar.HOUR_OF_DAY, 9);
        future.set(Calendar.MINUTE, 30);
        future.set(Calendar.SECOND, 0);
        check("schedule onceDate > 15 days resolves accurately",
                Math.abs(next - future.getTimeInMillis()) <= 1000L);
    }

    static void testArchive() throws Exception {
        check("archive safeEntryPath rejects NUL", Archive.safeEntryPath("a\0b.txt") == null);
        // Crafted tar header with negative size field
        byte[] tar = new byte[1024];
        byte[] name = "evil.txt".getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(name, 0, tar, 0, name.length);
        byte[] sizeField = "-0000000001\0".getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(sizeField, 0, tar, 124, sizeField.length);
        tar[156] = '0';
        Path tmp = Files.createTempDirectory("prism-tar-test");
        try {
            checkThrows("archive rejects negative tar size", IOException.class,
                    () -> Archive.extractTar(new ByteArrayInputStream(tar), false, tar.length,
                            tmp.toFile(), null));
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    static void testLocalSend() {
        LocalSend.PinGate gate = new LocalSend.PinGate();
        long t0 = 1000L;
        for (int i = 0; i < 80; i++) {
            gate.check("1234", "wrong", "10.0.0." + i, t0);
        }
        // After 61 seconds, expired entries should be pruned and access allowed again
        check("PinGate allows after expiry pruning",
                gate.check("1234", "1234", "10.0.0.1", t0 + 61_000L)
                        == LocalSend.PinGate.Result.OK);
        // Active rate limit still triggers TOO_MANY within window
        for (int i = 0; i < 5; i++) {
            gate.check("1234", "wrong", "10.0.1.9", t0 + 62_000L);
        }
        check("PinGate enforces TOO_MANY within window",
                gate.check("1234", "wrong", "10.0.1.9", t0 + 63_000L)
                        == LocalSend.PinGate.Result.TOO_MANY);
        check("LocalSend firstUrl strips trailing punctuation",
                "https://example.com/file.zip".equals(
                        LocalSend.firstUrl("Grab https://example.com/file.zip). Thanks!")));
    }

    static void testEngineCrossHostRedirectAnd416() throws Exception {
        // Injected transport (Java TCP is blocked in this VM; same pattern
        // as EngineTest). a.example redirects cross-host to b.example.
        AtomicReference<String> seenAuth = new AtomicReference<>("unset");
        AtomicReference<String> seenCookie = new AtomicReference<>("unset");
        byte[] payload = "HELLO-CROSS-HOST-WORLD!".getBytes(StandardCharsets.UTF_8);
        DownloadEngine.Transport transport = (url, headers) -> {
            DownloadEngine.Response r = new DownloadEngine.Response();
            if (url.contains("a.example")) {
                r.code = 302;
                r.headers.put("Location", "http://b.example/file");
                r.body = new ByteArrayInputStream(new byte[0]);
                return r;
            }
            seenAuth.set(headers.getOrDefault("Authorization", ""));
            seenCookie.set(headers.getOrDefault("Cookie", ""));
            String range = headers.get("Range");
            long start = 0, end = payload.length - 1;
            if (range != null) {
                String[] parts = range.substring(6).split("-", -1);
                start = Long.parseLong(parts[0]);
                if (!parts[1].isEmpty()) end = Math.min(Long.parseLong(parts[1]), end);
            }
            r.code = 206;
            r.headers.put("Content-Range", "bytes " + start + "-" + end + "/" + payload.length);
            r.headers.put("Accept-Ranges", "bytes");
            r.body = new ByteArrayInputStream(payload, (int) start, (int) (end - start + 1));
            return r;
        };
        DownloadEngine.Request req = new DownloadEngine.Request();
        req.url = "http://a.example/redir";
        req.connections = 1;
        req.cookies = "session=secret";
        req.headers = new LinkedHashMap<>();
        req.headers.put("Authorization", "Bearer secret-token");
        req.transport = transport;
        MemSink sink = new MemSink(payload.length);
        CountDownLatch latch = new CountDownLatch(1);
        AtomicReference<String> outcome = new AtomicReference<>("");
        DownloadEngine engine = new DownloadEngine(req, sink, new DownloadEngine.Listener() {
            public void onProbed(DownloadEngine.ProbeInfo p) {}
            public void onProgress(long d, long t, long s, int c) {}
            public void onCheckpoint(DownloadEngine.ResumeState s) {}
            public void onCompleted(long total) { outcome.set("ok"); latch.countDown(); }
            public void onPaused(DownloadEngine.ResumeState s) { outcome.set("paused"); latch.countDown(); }
            public void onFailed(String msg, boolean resumable) { outcome.set("fail:" + msg); latch.countDown(); }
        });
        engine.start();
        check("segmentsSnapshot non-null", engine.segmentsSnapshot() != null);
        boolean done = latch.await(10, TimeUnit.SECONDS);
        System.out.println("cross-host outcome=" + outcome.get());
        check("cross-host redirect download completes", done && "ok".equals(outcome.get()));
        check("cross-host redirect strips Authorization", seenAuth.get().isEmpty());
        check("cross-host redirect strips Cookie", seenCookie.get().isEmpty());
        check("cross-host redirect payload intact",
                Arrays.equals(payload, Arrays.copyOf(sink.buf, payload.length)));

        // 416 on segment fetch must fail, never fake-complete the segment.
        DownloadEngine.Transport t416 = (url, headers) -> {
            DownloadEngine.Response r = new DownloadEngine.Response();
            String range = headers.get("Range");
            if (range != null && range.equals("bytes=0-0")) {
                r.code = 206;
                r.headers.put("Content-Range", "bytes 0-0/9999");
                r.body = new ByteArrayInputStream(new byte[1]);
            } else {
                r.code = 416;
                r.headers.put("Content-Range", "bytes */9999");
                r.body = new ByteArrayInputStream(new byte[0]);
            }
            return r;
        };
        DownloadEngine.Request req2 = new DownloadEngine.Request();
        req2.url = "http://a.example/big";
        req2.connections = 1;
        req2.transport = t416;
        CountDownLatch latch2 = new CountDownLatch(1);
        AtomicReference<String> outcome2 = new AtomicReference<>("");
        new DownloadEngine(req2, new MemSink(9999), new DownloadEngine.Listener() {
            public void onProbed(DownloadEngine.ProbeInfo p) {}
            public void onProgress(long d, long t, long s, int c) {}
            public void onCheckpoint(DownloadEngine.ResumeState s) {}
            public void onCompleted(long total) { outcome2.set("ok"); latch2.countDown(); }
            public void onPaused(DownloadEngine.ResumeState s) { outcome2.set("paused"); latch2.countDown(); }
            public void onFailed(String msg, boolean resumable) { outcome2.set("fail:" + msg); latch2.countDown(); }
        }).start();
        boolean done2 = latch2.await(15, TimeUnit.SECONDS);
        System.out.println("416 outcome=" + outcome2.get());
        check("416 fails instead of fake-completing",
                done2 && outcome2.get().contains("416"));
    }

    static void testListPrepTiming() {
        List<Models.DownloadItem> list = new ArrayList<>(10_000);
        for (int i = 0; i < 10_000; i++) {
            Models.DownloadItem d = new Models.DownloadItem();
            d.id = i + 1;
            d.fileName = "file_" + (i % 500) + ".part" + (i % 20 + 1) + ".rar";
            d.url = "https://cdn.example.com/archive/" + d.fileName;
            d.status = (i % 3 == 0) ? "completed" : "queued";
            d.totalSize = (i % 100) * 1024L;
            list.add(d);
        }
        long start = System.nanoTime();
        for (int p = 0; p < 4; p++) {
            List<Models.DownloadItem> r = ListPrep.visible(list, "all", "", "name");
            if (r.isEmpty()) throw new AssertionError("empty result");
        }
        long ms = (System.nanoTime() - start) / 1_000_000L;
        System.out.println("audit listprep 10k timing — " + ms + " ms for 4 passes");
        check("listprep 10k completes quickly", ms < 5000);
    }


    static void testNotificationPolicy() {
        check("island none when idle",
            NotificationPolicy.islandOwner(0,0)==NotificationPolicy.IslandOwner.NONE);
        check("island single for one active",
            NotificationPolicy.islandOwner(1,0)==NotificationPolicy.IslandOwner.SINGLE);
        check("island summary for many",
            NotificationPolicy.islandOwner(3,0)==NotificationPolicy.IslandOwner.SUMMARY);
        check("island summary for one active + waiting",
            NotificationPolicy.islandOwner(1,2)==NotificationPolicy.IslandOwner.SUMMARY);
        check("island none paused-only",
            NotificationPolicy.islandOwner(0,2)==NotificationPolicy.IslandOwner.NONE);
        check("no group without summary (paused-only)",
            !NotificationPolicy.useGroup(0,2) && !NotificationPolicy.useGroup(1,0));
        check("group only with summary", NotificationPolicy.useGroup(2,0));
        check("identical content skipped",
            !NotificationPolicy.shouldPost("s#1","s",1000,"s#1","s",5000));
        check("percent change within 5s skipped",
            !NotificationPolicy.shouldPost("s#30","s",1000,"s#31","s",3000));
        check("percent unchanged never posts (speed-only change)",
            !NotificationPolicy.shouldPost("s#30","s",1000,"s#30","s",60000));
        check("percent change after 5s posts",
            NotificationPolicy.shouldPost("s#30","s",1000,"s#31","s",6001));
        check("state change posts immediately",
            NotificationPolicy.shouldPost("s#1","s",1000,"t#1","t",1100));
        check("summary progress capped like children",
            !NotificationPolicy.shouldPost("sum|1#10","sum|1",1000,"sum|1#11","sum|1",3000));
        check("summary percent after 5s posts",
            NotificationPolicy.shouldPost("sum|1#10","sum|1",1000,"sum|1#11","sum|1",6001));
    }
    static void testGrabberCredentials() {
        check("grabber creds same domain",
            Grabber.credentialsAllowed("https://a.example.com/x", "https://cdn.example.com/y"));
        check("grabber creds blocked cross-domain",
            !Grabber.credentialsAllowed("https://a.example.com/x", "https://evil.other/y"));
        check("grabber creds blocked https->http downgrade",
            !Grabber.credentialsAllowed("https://a.example.com/x", "http://a.example.com/y"));
    }
    static void testArchiveTraversal() {
        check("archive rejects ../", Archive.safeEntryPath("../evil.txt")==null
            || !Archive.safeEntryPath("../evil.txt").contains(".."));
        check("archive rejects absolute", Archive.safeEntryPath("/etc/passwd")==null
            || !Archive.safeEntryPath("/etc/passwd").startsWith("/"));
    }

    public static void main(String[] args) throws Exception {
        testBencode();
        testTorrent();
        testJson();
        testBatch();
        testSchedule();
        testArchive();
        testLocalSend();
        testEngineCrossHostRedirectAnd416();
        testListPrepTiming();
        testNotificationPolicy();
        testGrabberCredentials();
        testArchiveTraversal();
        System.out.println("V130Test: " + passed + " passed, " + failed + " failed");
        if (failed > 0) System.exit(1);
    }
}
