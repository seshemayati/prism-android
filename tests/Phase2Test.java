import com.sepehr.prism.core.*;
import com.sepehr.prism.engine.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

/**
 * Phase 2 JVM tests (pure logic + in-process transport; this VM blocks
 * Java TCP sockets): batch pattern expansion, grabber extraction/filter/
 * crawl, Digest + NTLM computation, checksum, scheduler next-trigger,
 * settings/list JSON round-trip, proxy host matching, mirror rotation/
 * benching and Digest/NTLM challenge handling through the engine.
 */
public class Phase2Test {
    static int failures = 0;

    static int check(String name, boolean ok, String detail) {
        System.out.println((ok ? "PASS " : "FAIL ") + name + " " + detail);
        return ok ? 0 : 1;
    }

    public static void main(String[] args) throws Exception {
        failures += testBatch();
        failures += testGrabber();
        failures += testDigest();
        failures += testNtlm();
        failures += testChecksum();
        failures += testScheduler();
        failures += testJsonRoundTrip();
        failures += testProxyMatching();
        failures += testEngineAuthAndMirrors();
        System.out.println(failures == 0 ? "ALL PHASE2 TESTS PASSED"
                : failures + " PHASE2 TEST(S) FAILED");
        System.exit(failures == 0 ? 0 : 1);
    }

    static int testBatch() throws Exception {
        int f = 0;
        List<String> a = Batch.expand("https://x/file[001-003].zip");
        f += check("batch padded", a.equals(Arrays.asList(
                "https://x/file001.zip", "https://x/file002.zip",
                "https://x/file003.zip")), a.toString());
        f += check("batch step", Batch.expand("f[1-10:2]").equals(
                Arrays.asList("f1", "f3", "f5", "f7", "f9")), "");
        f += check("batch descending", Batch.expand("f[3-1]").equals(
                Arrays.asList("f3", "f2", "f1")), "");
        f += check("batch letters", Batch.expand("f[a-c]").equals(
                Arrays.asList("fa", "fb", "fc")), "");
        f += check("batch letters step", Batch.expand("f[A-F:2]").equals(
                Arrays.asList("fA", "fC", "fE")), "");
        f += check("batch cartesian", Batch.expand("[a-b][1-2]").equals(
                Arrays.asList("a1", "a2", "b1", "b2")), "");
        f += check("batch ipv6 literal",
                Batch.expand("http://[::1]/f[1-2]").equals(
                        Arrays.asList("http://[::1]/f1", "http://[::1]/f2")), "");
        f += check("batch no range", Batch.expand("https://x/f.zip")
                .equals(Collections.singletonList("https://x/f.zip")), "");
        boolean tooMany = false;
        try { Batch.expand("f[1-20000]"); } catch (Batch.BatchException e) { tooMany = true; }
        f += check("batch limit", tooMany, "");
        boolean invalid = false;
        try { Batch.expand("f[a-Z]"); } catch (Batch.BatchException e) { invalid = true; }
        f += check("batch mixed case invalid", invalid, "");
        List<String> urls = Batch.extractUrls(
                "see https://a.com/x.zip, and http://b.com/y.pdf.\nhttps://a.com/x.zip");
        f += check("extract urls dedupe/trim", urls.equals(
                Arrays.asList("https://a.com/x.zip", "http://b.com/y.pdf")), urls.toString());
        return f;
    }

    static int testGrabber() {
        int f = 0;
        String html = "<a href=\"/files/a.zip\">a</a><a href='b.pdf'>b</a>"
                + "<a href=\"page2.html\">next</a><img src=\"img.png\">"
                + "<video src=\"v.mp4\"></video><a href=\"#frag\">x</a>"
                + "<a href=\"mailto:a@b.c\">m</a>"
                + "<img srcset=\"s1.jpg 1x, s2.jpg 2x\">";
        List<List<String>> links = Grabber.extractLinks("https://ex.com/dir/index.html", html);
        f += check("grabber links", links.get(0).equals(Arrays.asList(
                "https://ex.com/files/a.zip", "https://ex.com/dir/b.pdf",
                "https://ex.com/dir/page2.html")), links.get(0).toString());
        f += check("grabber embedded", links.get(1).contains("https://ex.com/dir/img.png")
                && links.get(1).contains("https://ex.com/dir/v.mp4")
                && links.get(1).contains("https://ex.com/dir/s2.jpg"), links.get(1).toString());
        Grabber.Config cfg = new Grabber.Config();
        cfg.extensions = new ArrayList<>(Arrays.asList("zip"));
        f += check("grabber ext filter", Grabber.isFileLink(cfg, "https://x/a.zip")
                && !Grabber.isFileLink(cfg, "https://x/a.pdf"), "");
        cfg.extensions.clear();
        f += check("grabber any non-html", Grabber.isFileLink(cfg, "https://x/a.bin")
                && !Grabber.isFileLink(cfg, "https://x/a.html")
                && !Grabber.isFileLink(cfg, "https://x/dir/"), "");
        f += check("grabber scope sameHost",
                Grabber.inScope("sameHost", "https://ex.com/", "https://ex.com/a")
                && !Grabber.inScope("sameHost", "https://ex.com/", "https://cdn.ex.com/a"), "");
        f += check("grabber scope sameDomain",
                Grabber.inScope("sameDomain", "https://www.ex.com/", "https://cdn.ex.com/a")
                && !Grabber.inScope("sameDomain", "https://www.ex.com/", "https://other.com/a"), "");
        f += check("grabber scope subPath",
                Grabber.inScope("subPath", "https://ex.com/dir/index.html", "https://ex.com/dir/a")
                && !Grabber.inScope("subPath", "https://ex.com/dir/index.html", "https://ex.com/other/a"), "");
        f += check("grabber credentials domain",
                Grabber.credentialsAllowed("https://ex.com/", "https://cdn.ex.com/a")
                && !Grabber.credentialsAllowed("https://ex.com/", "http://ex.com/a")
                && !Grabber.credentialsAllowed("https://ex.com/", "https://evil.com/a"), "");
        cfg.minSize = 100; cfg.maxSize = 1000;
        f += check("grabber size filter", Grabber.sizeOk(cfg, 500)
                && !Grabber.sizeOk(cfg, 50) && !Grabber.sizeOk(cfg, 5000)
                && !Grabber.sizeOk(cfg, -1), "");

        // In-process crawl: 2 pages deep, visited set stops the loop.
        Map<String, String> pages = new HashMap<>();
        pages.put("https://ex.com/", "<a href=\"/a.zip\">a</a><a href=\"/p2.html\">2</a>"
                + "<a href=\"/logout\">x</a>");
        pages.put("https://ex.com/p2.html", "<a href=\"/b.zip\">b</a><a href=\"/\">home</a>"
                + "<a href=\"https://other.com/c.zip\">c</a>");
        Grabber.Config crawl = new Grabber.Config();
        crawl.startUrl = "https://ex.com/";
        crawl.depth = 2;
        crawl.extensions = Arrays.asList("zip");
        List<Grabber.FoundFile> found = new Grabber.Crawler(crawl, new Grabber.Fetcher() {
            public Grabber.Page get(String url, Map<String, String> h) {
                String body = pages.get(url);
                if (body == null) return null;
                Grabber.Page p = new Grabber.Page();
                p.finalUrl = url; p.html = body; p.contentType = "text/html";
                return p;
            }
            public Grabber.Probe head(String url, Map<String, String> h) {
                Grabber.Probe p = new Grabber.Probe();
                p.size = 1234; p.mime = "application/zip";
                return p;
            }
        }, new Grabber.Listener() {
            public void onPage(String u, int d, int p, int q) {}
            public void onFile(Grabber.FoundFile file) {}
            public void onError(String u, String e) {}
            public void onFinished(int p, int files, boolean c) {}
        }).run();
        Set<String> foundUrls = new HashSet<>();
        for (Grabber.FoundFile file : found) foundUrls.add(file.url);
        f += check("grabber crawl", foundUrls.equals(new HashSet<>(Arrays.asList(
                "https://ex.com/a.zip", "https://ex.com/b.zip",
                "https://other.com/c.zip"))), foundUrls.toString());
        f += check("grabber crawl sizes", found.stream().allMatch(x -> x.size == 1234), "");
        return f;
    }

    static int testDigest() {
        // RFC 7616 §3.9.1 example (MD5, qop=auth).
        Map<String, String> ch = Auth.parseChallenge(
                "realm=\"http-auth@example.org\", qop=\"auth, auth-int\", "
                + "algorithm=MD5, nonce=\"7ypf/xlj9XXwfDPEoM4URrv/xwf94BcCAzFZH4GiTo0v\", "
                + "opaque=\"FQhe/qaU925kfnzjCev0ciny7QMkPqMAFRtzCUYo5tdS\"");
        String header = Auth.digest("GET", "/dir/index.html", "Mufasa",
                "Circle of Life", ch, "f2/wE4q74E6zIJEtWaHKaf5wv/H5QzzpXusqGemxURZJ", 1);
        return check("digest rfc7616",
                header.contains("response=\"8ca523f5e9506fed4657c9700eebdbec\""), header);
    }

    static int testNtlm() {
        int f = 0;
        f += check("md4 empty", Checksum.toHex(Auth.md4(new byte[0]))
                .equals("31d6cfe0d16ae931b73c59d7e0c089c0"), "");
        f += check("md4 abc", Checksum.toHex(Auth.md4(
                "abc".getBytes(StandardCharsets.US_ASCII)))
                .equals("a448017aaf21d8525fc10ae87aa6729d"), "");
        String type1 = Auth.ntlmType1("DOMAIN", "WS");
        byte[] t1 = Base64.getDecoder().decode(type1);
        f += check("ntlm type1", new String(t1, 0, 7, StandardCharsets.US_ASCII)
                .equals("NTLMSSP") && t1[8] == 1, type1);
        // Build a type 2 with known challenge/target info, parse it back,
        // then check the type 3 structure + NTLMv2 proof recomputation.
        byte[] challenge = {0x01, 0x23, 0x45, 0x67, (byte) 0x89, (byte) 0xab,
                (byte) 0xcd, (byte) 0xef};
        byte[] targetInfo = {2, 0, 12, 0, 'D', 0, 'O', 0, 'M', 0, 'A', 0,
                'I', 0, 'N', 0, 0, 0, 0, 0};
        byte[] t2 = new byte[48 + targetInfo.length];
        System.arraycopy("NTLMSSP\0".getBytes(StandardCharsets.US_ASCII), 0, t2, 0, 8);
        t2[8] = 2;
        System.arraycopy(challenge, 0, t2, 24, 8);
        t2[40] = (byte) targetInfo.length; t2[42] = (byte) targetInfo.length;
        t2[44] = 48;
        System.arraycopy(targetInfo, 0, t2, 48, targetInfo.length);
        Auth.NtlmChallenge parsed = Auth.parseType2(
                Base64.getEncoder().encodeToString(t2));
        f += check("ntlm type2 parse", Arrays.equals(parsed.serverChallenge, challenge)
                && Arrays.equals(parsed.targetInfo, targetInfo), "");
        byte[] clientChallenge = {(byte) 0xaa, (byte) 0xaa, (byte) 0xaa, (byte) 0xaa,
                (byte) 0xaa, (byte) 0xaa, (byte) 0xaa, (byte) 0xaa};
        String type3 = Auth.ntlmType3("User", "Password", "Domain", "WS",
                parsed, clientChallenge, 0L);
        byte[] t3 = Base64.getDecoder().decode(type3);
        f += check("ntlm type3 header", t3[8] == 3, type3);
        int ntLen = (t3[20] & 0xff) | ((t3[21] & 0xff) << 8);
        int ntOff = (t3[24] & 0xff) | ((t3[25] & 0xff) << 8);
        // Recompute NT proof independently.
        byte[] ntHash = Auth.md4("Password".getBytes(StandardCharsets.UTF_16LE));
        byte[] ntHashV2 = Auth.hmacMd5(ntHash,
                "USERDomain".getBytes(StandardCharsets.UTF_16LE));
        byte[] blob = Arrays.copyOfRange(t3, ntOff + 16, ntOff + ntLen);
        byte[] proofInput = new byte[8 + blob.length];
        System.arraycopy(challenge, 0, proofInput, 0, 8);
        System.arraycopy(blob, 0, proofInput, 8, blob.length);
        byte[] proof = Auth.hmacMd5(ntHashV2, proofInput);
        f += check("ntlmv2 proof", Arrays.equals(proof,
                Arrays.copyOfRange(t3, ntOff, ntOff + 16)), Checksum.toHex(proof));
        return f;
    }

    static int testChecksum() throws Exception {
        int f = 0;
        byte[] data = "hello prism".getBytes(StandardCharsets.UTF_8);
        String sha = Checksum.hashHex("SHA-256", data);
        f += check("checksum autodetect", Checksum.parse(sha).algo.equals("SHA-256")
                && Checksum.parse("md5:" + Checksum.hashHex("MD5", data)).algo.equals("MD5")
                && Checksum.parse(Checksum.hashHex("SHA-1", data)).algo.equals("SHA-1"), "");
        f += check("checksum reject", Checksum.parse("sha256:xyz") == null
                && Checksum.parse("abcd") == null && Checksum.parse("") == null, "");
        f += check("checksum verify", Checksum.verify(Checksum.parse(sha),
                new ByteArrayInputStream(data))
                && !Checksum.verify(Checksum.parse(sha),
                        new ByteArrayInputStream("other".getBytes(StandardCharsets.UTF_8))), "");
        return f;
    }

    static long at(int y, int mo, int d, int h, int mi) {
        Calendar c = Calendar.getInstance();
        c.set(y, mo - 1, d, h, mi, 0);
        c.set(Calendar.MILLISECOND, 0);
        return c.getTimeInMillis();
    }

    static int testScheduler() {
        int f = 0;
        Schedule s = new Schedule();
        s.enabled = true;
        s.startTime = "02:00";
        s.stopTime = "06:00";
        // 2026-10-14 is a Wednesday.
        f += check("schedule next daily",
                s.nextStart(at(2026, 10, 14, 1, 0)) == at(2026, 10, 14, 2, 0)
                && s.nextStart(at(2026, 10, 14, 3, 0)) == at(2026, 10, 15, 2, 0), "");
        long[] trig = s.nextTrigger(at(2026, 10, 14, 3, 0));
        f += check("schedule next trigger stop",
                trig != null && trig[0] == at(2026, 10, 14, 6, 0) && trig[1] == 0, "");
        s.days = Arrays.asList(4); // Thursdays only
        f += check("schedule weekday",
                s.nextStart(at(2026, 10, 14, 1, 0)) == at(2026, 10, 15, 2, 0), "");
        s.days = new ArrayList<>();
        s.onceDate = "2026-10-20";
        f += check("schedule once",
                s.nextStart(at(2026, 10, 14, 9, 0)) == at(2026, 10, 20, 2, 0)
                && s.nextStart(at(2026, 10, 21, 9, 0)) == -1, "");
        s.onceDate = null;
        boolean[] due = s.due(at(2026, 10, 14, 1, 59), at(2026, 10, 14, 2, 0));
        f += check("schedule due crossing", due[0] && !due[1], "");
        boolean[] missed = s.due(at(2026, 10, 14, 1, 0), at(2026, 10, 14, 3, 0));
        f += check("schedule catch-up window", !missed[0], "");
        boolean[] caught = s.due(at(2026, 10, 14, 1, 0), at(2026, 10, 14, 2, 20));
        f += check("schedule catch-up recent", caught[0], "");
        return f;
    }

    static int testJsonRoundTrip() {
        int f = 0;
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("app", "prism");
        root.put("version", 1);
        Map<String, Object> settings = new LinkedHashMap<>();
        settings.put("appearance.theme", "dark");
        settings.put("downloads.defaultConnections", "8");
        settings.put("general.notifications", "true");
        root.put("settings", settings);
        List<Object> items = new ArrayList<>();
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("url", "https://x/f.zip?a=1&b=\"q\"");
        item.put("fileName", "فایل.zip");
        item.put("size", 123456789L);
        item.put("mirrors", Arrays.asList("https://m1/f.zip", "https://m2/f.zip"));
        items.add(item);
        root.put("items", items);
        String text = Json.write(root);
        Map<String, Object> back = Json.parseObject(text);
        f += check("json round-trip settings",
                "dark".equals(Json.obj(back.get("settings")).get("appearance.theme")), text);
        Map<String, Object> backItem = Json.obj(Json.list(back, "items").get(0));
        f += check("json round-trip item", "فایل.zip".equals(backItem.get("fileName"))
                && Json.num(backItem, "size", 0) == 123456789L
                && Json.list(backItem, "mirrors").size() == 2, "");
        boolean bad = false;
        try { Json.parse("{oops"); } catch (IllegalArgumentException e) { bad = true; }
        f += check("json rejects garbage", bad, "");
        // Grabber config/results JSON persistence shape
        Grabber.Config cfg = new Grabber.Config();
        cfg.startUrl = "https://ex.com/";
        cfg.extensions = Arrays.asList("zip", "pdf");
        Grabber.Config cfg2 = Grabber.Config.fromJson(
                Json.parseObject(Json.write(cfg.toJson())));
        f += check("grabber config json", cfg2.startUrl.equals(cfg.startUrl)
                && cfg2.extensions.equals(cfg.extensions) && cfg2.depth == 2, "");
        return f;
    }

    static int testProxyMatching() {
        int f = 0;
        ProxySpec spec = new ProxySpec();
        spec.mode = "http"; spec.host = "127.0.0.1"; spec.port = 8080;
        spec.bypass = new ArrayList<>(Arrays.asList("*.local", "intranet.example.com"));
        f += check("proxy applies", spec.appliesTo("https://example.com/f")
                && !spec.appliesTo("https://host.local/f")
                && !spec.appliesTo("https://sub.intranet.example.com/f"), "");
        spec.onlyListed = true;
        spec.onlyFor = Arrays.asList("example.com");
        f += check("proxy only-listed", spec.appliesTo("https://cdn.example.com/f")
                && !spec.appliesTo("https://other.com/f"), "");
        spec.mode = "none";
        f += check("proxy none", spec.toJavaProxy("https://example.com/f")
                == java.net.Proxy.NO_PROXY, "");
        spec.mode = "socks5"; spec.onlyListed = false; spec.bypass.clear();
        f += check("proxy socks type", spec.toJavaProxy("https://example.com/f").type()
                == java.net.Proxy.Type.SOCKS, "");
        return f;
    }

    /** Engine through in-process transport: Digest challenge, NTLM
     *  handshake, mirror validation + rotation + benching. */
    static int testEngineAuthAndMirrors() throws Exception {
        int f = 0;
        byte[] data = new byte[2 * 1024 * 1024 + 999];
        new Random(7).nextBytes(data);
        Path dir = Files.createTempDirectory("prism-phase2");

        // Digest: first request 401, retry with Authorization succeeds.
        AtomicInteger digestCalls = new AtomicInteger();
        DownloadEngine.Transport digestTransport = (url, headers) -> {
            DownloadEngine.Response r = new DownloadEngine.Response();
            if (!headers.containsKey("Authorization")
                    || !headers.get("Authorization").startsWith("Digest")) {
                digestCalls.incrementAndGet();
                r.code = 401;
                r.headers.put("WWW-Authenticate",
                        "Digest realm=\"r\", nonce=\"abc123\", qop=\"auth\", algorithm=MD5");
                r.body = new ByteArrayInputStream(new byte[0]);
                return r;
            }
            return rangeResponse(data, headers);
        };
        f += runEngine(dir, "digest.bin", digestTransport, req -> {
            req.username = "u"; req.password = "p"; req.authMode = "digest";
        }, data, "engine digest challenge");

        // NTLM: 401 -> type1 -> 401+type2 -> type3 -> success.
        DownloadEngine.Transport ntlmTransport = (url, headers) -> {
            DownloadEngine.Response r = new DownloadEngine.Response();
            String auth = headers.get("Authorization");
            if (auth == null || !auth.startsWith("NTLM")) {
                r.code = 401;
                r.headers.put("WWW-Authenticate", "NTLM");
                r.body = new ByteArrayInputStream(new byte[0]);
                return r;
            }
            byte[] msg = Base64.getDecoder().decode(auth.substring(5));
            if (msg[8] == 1) {
                byte[] t2 = new byte[48];
                System.arraycopy("NTLMSSP\0".getBytes(StandardCharsets.US_ASCII), 0, t2, 0, 8);
                t2[8] = 2;
                for (int i = 0; i < 8; i++) t2[24 + i] = (byte) (i + 1);
                r.code = 401;
                r.headers.put("WWW-Authenticate",
                        "NTLM " + Base64.getEncoder().encodeToString(t2));
                r.body = new ByteArrayInputStream(new byte[0]);
                return r;
            }
            return rangeResponse(data, headers); // type 3 accepted
        };
        f += runEngine(dir, "ntlm.bin", ntlmTransport, req -> {
            req.username = "DOMAIN\\u"; req.password = "p"; req.authMode = "ntlm";
        }, data, "engine ntlm handshake");

        // Mirrors: one good mirror (same size), one wrong-size (dropped),
        // primary range requests fail after probe so workers must use mirror.
        Set<String> hostsSeen = ConcurrentHashMap.newKeySet();
        DownloadEngine.Transport mirrorTransport = (url, headers) -> {
            hostsSeen.add(url);
            String range = headers.get("Range");
            boolean probe = "bytes=0-0".equals(range);
            if (url.contains("bad-mirror")) {
                DownloadEngine.Response r = new DownloadEngine.Response();
                r.code = 206;
                r.headers.put("Content-Range", "bytes 0-0/111");
                r.body = new ByteArrayInputStream(new byte[1]);
                return r;
            }
            if (url.contains("primary") && !probe)
                throw new IOException("primary down");
            return rangeResponse(data, headers);
        };
        f += runEngine(dir, "mirror.bin", mirrorTransport, req -> {
            req.url = "http://primary/f.bin";
            req.mirrors = Arrays.asList("http://bad-mirror/f.bin", "http://good-mirror/f.bin");
            req.maxRetries = 3;
        }, data, "engine mirrors validate+rotate");
        f += check("mirror good host used",
                hostsSeen.stream().anyMatch(u -> u.contains("good-mirror")),
                hostsSeen.toString());
        return f;
    }

    interface ReqSetup { void apply(DownloadEngine.Request req); }

    static int runEngine(Path dir, String name, DownloadEngine.Transport transport,
                         ReqSetup setup, byte[] data, String label) throws Exception {
        Path out = dir.resolve(name);
        CountDownLatch done = new CountDownLatch(1);
        String[] outcome = {"none"};
        String[] error = {""};
        DownloadEngine.Request req = new DownloadEngine.Request();
        req.url = "http://test.local/f.bin";
        req.transport = transport;
        req.connections = 4;
        setup.apply(req);
        DownloadEngine e = new DownloadEngine(req, new EngineTest.FileSink(out),
                new DownloadEngine.Listener() {
                    public void onProbed(DownloadEngine.ProbeInfo p) {}
                    public void onProgress(long d, long t, long s, int c) {}
                    public void onCheckpoint(DownloadEngine.ResumeState s) {}
                    public void onCompleted(long total) { outcome[0] = "completed"; done.countDown(); }
                    public void onPaused(DownloadEngine.ResumeState s) { outcome[0] = "paused"; done.countDown(); }
                    public void onFailed(String err, boolean fatal) {
                        outcome[0] = "failed"; error[0] = err; done.countDown();
                    }
                });
        e.start();
        done.await(60, TimeUnit.SECONDS);
        boolean ok = outcome[0].equals("completed")
                && Arrays.equals(Files.readAllBytes(out), data);
        return check(label, ok, "outcome=" + outcome[0] + " err=" + error[0]);
    }

    static DownloadEngine.Response rangeResponse(byte[] data, Map<String, String> headers) {
        DownloadEngine.Response r = new DownloadEngine.Response();
        r.headers.put("ETag", "\"v1\"");
        String range = headers.get("Range");
        if (range != null) {
            String spec = range.substring("bytes=".length());
            String[] parts = spec.split("-", -1);
            long start = Long.parseLong(parts[0]);
            long end = parts[1].isEmpty() ? data.length - 1
                    : Math.min(Long.parseLong(parts[1]), data.length - 1);
            if (start >= data.length) {
                r.code = 416;
                r.body = new ByteArrayInputStream(new byte[0]);
                return r;
            }
            int len = (int) (end - start + 1);
            r.code = 206;
            r.headers.put("Content-Range", "bytes " + start + "-" + end + "/" + data.length);
            r.body = new ByteArrayInputStream(data, (int) start, len);
        } else {
            r.code = 200;
            r.headers.put("Content-Length", String.valueOf(data.length));
            r.body = new ByteArrayInputStream(data);
        }
        return r;
    }
}
