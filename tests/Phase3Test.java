import com.sepehr.prism.engine.*;
import com.sepehr.prism.proto.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.*;
import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * Phase 3 protocol tests, all in-process (this VM blocks Java sockets):
 * HLS master/media/AES-128/byterange/MAP parsing + segment assembly via a
 * fake fetcher + AES decrypt vector; DASH MPD parsing + template expansion
 * + assembly; FTP reply framing/PASV/EPSV parsing + REST multi-connection
 * download against a fake FTP server; bencode round-trip, torrent fixture,
 * magnet parsing, rarest-first picker, SHA-1 verification, simulated peer
 * exchange (handshake/bitfield/request/piece + ut_metadata), UDP tracker
 * packet codec, DHT KRPC codec + routing + query handling.
 */
public class Phase3Test {
    static int failures = 0, checks = 0;

    static void check(String name, boolean ok, String detail) {
        checks++;
        System.out.println((ok ? "PASS " : "FAIL ") + name
                + (detail == null || detail.isEmpty() ? "" : " — " + detail));
        if (!ok) failures++;
    }

    static final class MemSink implements Sink {
        byte[] data = new byte[0];
        public synchronized void writeAt(long off, byte[] b, int o, int l) {
            if (off + l > data.length) data = Arrays.copyOf(data, (int) (off + l));
            System.arraycopy(b, o, data, (int) off, l);
        }
        public synchronized void setLength(long len) {
            data = Arrays.copyOf(data, (int) len);
        }
        public synchronized long length() { return data.length; }
        public synchronized void sync() {}
        public synchronized void close() {}
    }

    static final class Events implements Proto.Events {
        final CountDownLatch done = new CountDownLatch(1);
        volatile String outcome = "none", error = "", state = "";
        volatile long total = -1;
        public void onProbed(long t, boolean r) {}
        public void onProgress(long d, long t, long s, int c, long u) {}
        public void onCheckpoint(String s) { state = s; }
        public void onCompleted(long t) { outcome = "completed"; total = t; done.countDown(); }
        public void onPaused(String s) { state = s; outcome = "paused"; done.countDown(); }
        public void onFailed(String e) { outcome = "failed"; error = e; done.countDown(); }
        public void onStopped() {}
    }

    /** In-process HTTP: map of URL -> bytes, honours Range. */
    static final class FakeFetcher implements Proto.Fetcher {
        final Map<String, byte[]> files = new HashMap<>();
        final Map<String, String> types = new HashMap<>();
        public Proto.FetchResult open(String url, Map<String, String> headers,
                                      long rangeStart, long rangeEnd)
                throws IOException {
            byte[] data = files.get(url);
            Proto.FetchResult r = new Proto.FetchResult();
            r.finalUrl = url;
            r.contentType = types.get(url);
            if (data == null) {
                r.code = 404;
                r.body = new ByteArrayInputStream(new byte[0]);
                return r;
            }
            if (rangeStart >= 0) {
                int start = (int) Math.min(rangeStart, data.length);
                int end = rangeEnd >= rangeStart
                        ? (int) Math.min(rangeEnd + 1, data.length) : data.length;
                r.code = 206;
                r.body = new ByteArrayInputStream(
                        Arrays.copyOfRange(data, start, end));
            } else {
                r.code = 200;
                r.body = new ByteArrayInputStream(data);
            }
            return r;
        }
        void put(String url, String text) {
            files.put(url, text.getBytes(StandardCharsets.UTF_8));
        }
        void put(String url, byte[] data) { files.put(url, data); }
    }

    public static void main(String[] args) throws Exception {
        testKinds();
        testHlsParse();
        testHlsAesVector();
        testHlsAssembly();
        testHlsResume();
        testDash();
        testFtpFraming();
        testFtpDownload();
        testBencode();
        testTorrentFixture();
        testMagnet();
        testPicker();
        testPeerExchange();
        testMetadataExchange();
        testUdpTracker();
        testHttpTracker();
        testDht();
        testPortMap();
        System.out.println(checks + " checks, " + failures + " failures");
        System.out.println(failures == 0 ? "ALL TESTS PASSED"
                : failures + " TEST(S) FAILED");
        System.exit(failures == 0 ? 0 : 1);
    }

    static void testKinds() {
        check("kind hls", Proto.kindOf("https://x/v.m3u8?t=1").equals("hls"), "");
        check("kind dash", Proto.kindOf("https://x/m.mpd").equals("dash"), "");
        check("kind ftp", Proto.kindOf("ftp://h/f").equals("ftp")
                && Proto.kindOf("ftps://h/f").equals("ftp"), "");
        check("kind magnet", Proto.kindOf("magnet:?xt=urn:btih:abc").equals("torrent"), "");
        check("kind content-type",
                "hls".equals(Proto.kindOfContentType("application/vnd.apple.mpegurl"))
                && "dash".equals(Proto.kindOfContentType("application/dash+xml")), "");
    }

    static void testHlsParse() throws Exception {
        String master = "#EXTM3U\n"
                + "#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"a\",NAME=\"en\",DEFAULT=YES,URI=\"en.m3u8\"\n"
                + "#EXT-X-STREAM-INF:BANDWIDTH=800000,RESOLUTION=640x360,CODECS=\"avc1.4d401f,mp4a.40.2\",AUDIO=\"a\"\nlow.m3u8\n"
                + "#EXT-X-STREAM-INF:BANDWIDTH=5000000,RESOLUTION=1920x1080,CODECS=\"avc1.640028,mp4a.40.2\",AUDIO=\"a\"\nhigh.m3u8\n"
                + "#EXT-X-STREAM-INF:BANDWIDTH=2000000,RESOLUTION=1280x720,CODECS=\"avc1.4d401f\",AUDIO=\"a\"\nmid.m3u8\n";
        Hls.Master m = Hls.parseMaster(master, "https://ex.com/v/master.m3u8");
        check("hls master variants", m.variants.size() == 3
                && m.variants.get(1).height == 1080
                && m.variants.get(1).url.equals("https://ex.com/v/high.m3u8"), "");
        check("hls choose best <=1080", Hls.chooseVariant(m.variants, 1080) == 1, "");
        check("hls choose <=720", Hls.chooseVariant(m.variants, 720) == 2, "");
        check("hls choose <=100 falls to smallest",
                Hls.chooseVariant(m.variants, 100) == 0, "");
        Hls.Rendition audio = Hls.chooseAudio(m, m.variants.get(1));
        check("hls audio rendition", audio != null
                && audio.uri.equals("https://ex.com/v/en.m3u8"), "");

        String media = "#EXTM3U\n#EXT-X-VERSION:6\n#EXT-X-TARGETDURATION:2\n"
                + "#EXT-X-MEDIA-SEQUENCE:10\n"
                + "#EXT-X-MAP:URI=\"init.mp4\",BYTERANGE=\"720@0\"\n"
                + "#EXT-X-KEY:METHOD=AES-128,URI=\"k.bin\",IV=0x0000000000000000000000000000002a\n"
                + "#EXTINF:2,\n#EXT-X-BYTERANGE:100@0\nall.m4s\n"
                + "#EXTINF:2,\n#EXT-X-BYTERANGE:50\nall.m4s\n"
                + "#EXT-X-KEY:METHOD=NONE\n"
                + "#EXTINF:2,\nplain.m4s\n#EXT-X-ENDLIST\n";
        Hls.Media parsed = Hls.parseMedia(media, "https://ex.com/v/media.m3u8");
        check("hls media segments+init", parsed.segments.size() == 4
                && parsed.segments.get(0).init && parsed.fmp4 && parsed.endList, "");
        check("hls map byterange", parsed.segments.get(0).byteRangeLength == 720
                && parsed.segments.get(0).byteRangeOffset == 0, "");
        check("hls byterange chain", parsed.segments.get(1).byteRangeOffset == 0
                && parsed.segments.get(2).byteRangeOffset == 100
                && parsed.segments.get(2).byteRangeLength == 50, "");
        check("hls key+iv", parsed.segments.get(1).keyUrl != null
                && parsed.segments.get(1).keyIv[15] == 0x2a
                && parsed.segments.get(3).keyUrl == null, "");
        check("hls sequence", parsed.segments.get(1).sequence == 10
                && parsed.segments.get(3).sequence == 12, "");
        check("hls iv from sequence",
                Hls.ivForSequence(0x0102030405060708L)[15] == 0x08
                && Hls.ivForSequence(7)[8] == 0, "");

        String live = "#EXTM3U\n#EXT-X-TARGETDURATION:2\n#EXTINF:2,\na.ts\n";
        check("hls live detection",
                !Hls.parseMedia(live, "https://ex.com/").endList, "");
        boolean drm = false;
        try {
            Hls.parseMedia("#EXTM3U\n#EXT-X-KEY:METHOD=SAMPLE-AES,URI=\"k\"\n"
                    + "#EXTINF:2,\na.ts\n#EXT-X-ENDLIST\n", "https://ex.com/");
        } catch (IOException e) { drm = e.getMessage().contains("DRM"); }
        check("hls SAMPLE-AES rejected", drm, "");
    }

    static byte[] aesEncrypt(byte[] plain, byte[] key, byte[] iv) throws Exception {
        Cipher cipher = Cipher.getInstance("AES/CBC/PKCS5Padding");
        cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"),
                new IvParameterSpec(iv));
        return cipher.doFinal(plain);
    }

    static void testHlsAesVector() throws Exception {
        // NIST-style known vector through the decrypt path.
        byte[] key = Proto.unhex("2b7e151628aed2a6abf7158809cf4f3c");
        byte[] iv = Proto.unhex("000102030405060708090a0b0c0d0e0f");
        byte[] plain = "hello prism hls segment!".getBytes(StandardCharsets.UTF_8);
        byte[] cipher = aesEncrypt(plain, key, iv);
        byte[] back = Hls.decryptAes128(cipher, key, iv);
        check("hls AES-128 decrypt vector", Arrays.equals(plain, back), "");
    }

    static void testHlsAssembly() throws Exception {
        FakeFetcher fetcher = new FakeFetcher();
        byte[] key = new byte[16];
        new Random(7).nextBytes(key);
        fetcher.put("https://ex.com/k.bin", key);
        StringBuilder playlist = new StringBuilder(
                "#EXTM3U\n#EXT-X-TARGETDURATION:2\n#EXT-X-MEDIA-SEQUENCE:0\n"
                + "#EXT-X-KEY:METHOD=AES-128,URI=\"k.bin\"\n");
        ByteArrayOutputStream expected = new ByteArrayOutputStream();
        for (int i = 0; i < 6; i++) {
            byte[] segment = new byte[1000 + i * 137];
            new Random(100 + i).nextBytes(segment);
            expected.write(segment);
            fetcher.put("https://ex.com/seg" + i + ".ts",
                    aesEncrypt(segment, key, Hls.ivForSequence(i)));
            playlist.append("#EXTINF:2,\nseg").append(i).append(".ts\n");
        }
        playlist.append("#EXT-X-ENDLIST\n");
        fetcher.put("https://ex.com/media.m3u8", playlist.toString());
        MemSink sink = new MemSink();
        Events events = new Events();
        Hls.Runner runner = new Hls.Runner("https://ex.com/media.m3u8", fetcher,
                sink, null, 4, 0, null, 1080, -1, false, "", events);
        runner.start();
        runner.join(10_000);
        check("hls assembly completes", events.outcome.equals("completed"),
                events.error);
        check("hls assembly bytes (AES+parallel+order)",
                Arrays.equals(expected.toByteArray(), sink.data),
                sink.data.length + " vs " + expected.size());
    }

    static void testHlsResume() throws Exception {
        FakeFetcher fetcher = new FakeFetcher();
        StringBuilder playlist = new StringBuilder(
                "#EXTM3U\n#EXT-X-TARGETDURATION:2\n");
        ByteArrayOutputStream expected = new ByteArrayOutputStream();
        for (int i = 0; i < 4; i++) {
            byte[] segment = ("segment-" + i + ";").getBytes(StandardCharsets.UTF_8);
            expected.write(segment);
            fetcher.put("https://ex.com/s" + i + ".ts", segment);
            playlist.append("#EXTINF:2,\ns").append(i).append(".ts\n");
        }
        playlist.append("#EXT-X-ENDLIST\n");
        fetcher.put("https://ex.com/m.m3u8", playlist.toString());
        // Simulate a previous run that finished 2 segments (20 bytes).
        MemSink sink = new MemSink();
        sink.writeAt(0, expected.toByteArray(), 0, 20);
        Map<String, String> state = new LinkedHashMap<>();
        state.put("doneSegments", "2");
        state.put("doneBytes", "20");
        Events events = new Events();
        Hls.Runner runner = new Hls.Runner("https://ex.com/m.m3u8", fetcher,
                sink, null, 2, 0, null, 1080, -1, false,
                Proto.encodeState(state), events);
        runner.start();
        runner.join(10_000);
        check("hls resume from segment state",
                events.outcome.equals("completed")
                        && Arrays.equals(expected.toByteArray(), sink.data),
                events.error);
    }

    static void testDash() throws Exception {
        String mpd = "<?xml version=\"1.0\"?>\n"
                + "<MPD type=\"static\" mediaPresentationDuration=\"PT12S\" "
                + "xmlns=\"urn:mpeg:dash:schema:mpd:2011\">\n"
                + "<Period duration=\"PT12S\">\n"
                + "<AdaptationSet contentType=\"video\" mimeType=\"video/mp4\">\n"
                + "<SegmentTemplate timescale=\"1000\" duration=\"2000\" "
                + "initialization=\"$RepresentationID$/init.mp4\" "
                + "media=\"$RepresentationID$/$Number%03d$.m4s\" startNumber=\"1\"/>\n"
                + "<Representation id=\"lo\" bandwidth=\"100000\" width=\"640\" height=\"360\" codecs=\"avc1.4d401f\"/>\n"
                + "<Representation id=\"hi\" bandwidth=\"900000\" width=\"1920\" height=\"1080\" codecs=\"avc1.640028\"/>\n"
                + "</AdaptationSet>\n"
                + "<AdaptationSet contentType=\"audio\" mimeType=\"audio/mp4\" lang=\"en\">\n"
                + "<SegmentTemplate timescale=\"48000\" initialization=\"a/init.mp4\" media=\"a/$Time$.m4s\">\n"
                + "<SegmentTimeline><S t=\"0\" d=\"96000\" r=\"5\"/></SegmentTimeline>\n"
                + "</SegmentTemplate>\n"
                + "<Representation id=\"aud\" bandwidth=\"128000\" codecs=\"mp4a.40.2\"/>\n"
                + "</AdaptationSet>\n</Period></MPD>";
        Dash.Mpd parsed = Dash.parse(mpd, "https://ex.com/d/manifest.mpd");
        check("dash reps", parsed.videoReps().size() == 2
                && parsed.audioReps().size() == 1 && !parsed.dynamic, "");
        check("dash choose <=720", Dash.choose(parsed.videoReps(), 720).id.equals("lo"), "");
        List<Dash.SegmentRef> video = Dash.segments(parsed, parsed.videoReps().get(1));
        check("dash template segments", video.size() == 7 && video.get(0).init
                && video.get(0).url.equals("https://ex.com/d/hi/init.mp4")
                && video.get(1).url.equals("https://ex.com/d/hi/001.m4s")
                && video.get(6).url.equals("https://ex.com/d/hi/006.m4s"),
                video.size() + " segments");
        List<Dash.SegmentRef> audio = Dash.segments(parsed, parsed.audioReps().get(0));
        check("dash timeline segments", audio.size() == 7
                && audio.get(1).url.equals("https://ex.com/d/a/0.m4s")
                && audio.get(2).url.equals("https://ex.com/d/a/96000.m4s"), "");
        check("dash template fill",
                Dash.fillTemplate("$RepresentationID$/seg-$Number%05d$-$Bandwidth$-$$.m4s",
                        "v1", 500, 7, 0).equals("v1/seg-00007-500-$.m4s"), "");
        check("dash iso duration", Dash.parseIsoDuration("PT1H2M3.5S") == 3723.5
                && Dash.parseIsoDuration("P1DT2H") == 93600, "");

        // SegmentList + SegmentBase parsing.
        String listMpd = "<MPD type=\"static\" mediaPresentationDuration=\"PT4S\">"
                + "<Period><AdaptationSet mimeType=\"video/mp4\">"
                + "<Representation id=\"v\" bandwidth=\"1\">"
                + "<SegmentList><Initialization sourceURL=\"init.mp4\"/>"
                + "<SegmentURL media=\"s1.m4s\" mediaRange=\"0-99\"/>"
                + "<SegmentURL media=\"s2.m4s\"/></SegmentList>"
                + "</Representation></AdaptationSet>"
                + "<AdaptationSet mimeType=\"audio/mp4\">"
                + "<Representation id=\"a\" bandwidth=\"1\">"
                + "<BaseURL>audio.m4a</BaseURL><SegmentBase indexRange=\"0-10\"/>"
                + "</Representation></AdaptationSet></Period></MPD>";
        Dash.Mpd listParsed = Dash.parse(listMpd, "https://ex.com/m.mpd");
        List<Dash.SegmentRef> listed = Dash.segments(listParsed,
                listParsed.videoReps().get(0));
        check("dash SegmentList", listed.size() == 3 && listed.get(0).init
                && listed.get(1).rangeStart == 0 && listed.get(1).rangeEnd == 99, "");
        List<Dash.SegmentRef> base = Dash.segments(listParsed,
                listParsed.audioReps().get(0));
        check("dash SegmentBase", base.size() == 1
                && base.get(0).url.equals("https://ex.com/audio.m4a"), "");

        // Assembly through the runner (video + separate audio).
        FakeFetcher fetcher = new FakeFetcher();
        fetcher.put("https://ex.com/d/manifest.mpd", mpd);
        ByteArrayOutputStream expectedVideo = new ByteArrayOutputStream();
        fetcher.put("https://ex.com/d/hi/init.mp4", "INIT".getBytes(StandardCharsets.UTF_8));
        expectedVideo.write("INIT".getBytes(StandardCharsets.UTF_8));
        for (int i = 1; i <= 6; i++) {
            byte[] segment = ("v" + i + ";").getBytes(StandardCharsets.UTF_8);
            expectedVideo.write(segment);
            fetcher.put("https://ex.com/d/hi/00" + i + ".m4s", segment);
        }
        fetcher.put("https://ex.com/d/a/init.mp4", "AINIT".getBytes(StandardCharsets.UTF_8));
        ByteArrayOutputStream expectedAudio = new ByteArrayOutputStream();
        expectedAudio.write("AINIT".getBytes(StandardCharsets.UTF_8));
        for (int i = 0; i < 6; i++) {
            byte[] segment = ("a" + i + ";").getBytes(StandardCharsets.UTF_8);
            expectedAudio.write(segment);
            fetcher.put("https://ex.com/d/a/" + (i * 96000) + ".m4s", segment);
        }
        MemSink videoSink = new MemSink(), audioSink = new MemSink();
        Events events = new Events();
        Dash.Runner runner = new Dash.Runner("https://ex.com/d/manifest.mpd",
                fetcher, videoSink, audioSink, 4, 0, null, 1080, "", "",
                false, "", events);
        runner.start();
        runner.join(10_000);
        check("dash assembly completes", events.outcome.equals("completed"),
                events.error);
        check("dash assembly bytes",
                Arrays.equals(expectedVideo.toByteArray(), videoSink.data)
                        && Arrays.equals(expectedAudio.toByteArray(), audioSink.data), "");
    }

    // ------------------------------------------------------------ FTP fake
    static final class FakeFtpServer implements Ftp.ChannelFactory {
        final byte[] file;
        final List<String> commands = Collections.synchronizedList(new ArrayList<>());
        FakeFtpServer(byte[] file) { this.file = file; }

        public Ftp.Channel connect(String host, int port) throws IOException {
            if (port == 2121) return new ControlChannel();
            return new DataChannel(port);
        }

        final class ControlChannel implements Ftp.Channel {
            final PipedOutputStream toClient = new PipedOutputStream();
            final PipedInputStream fromClient;
            final PipedInputStream clientIn;
            final PipedOutputStream clientOut;
            long restOffset = 0;
            int dataPort = 0;
            ControlChannel() throws IOException {
                clientIn = new PipedInputStream(toClient, 65536);
                PipedOutputStream out = new PipedOutputStream();
                fromClient = new PipedInputStream(out, 65536);
                clientOut = out;
                Thread thread = new Thread(this::serve, "fake-ftp");
                thread.setDaemon(true);
                thread.start();
            }
            public InputStream in() { return clientIn; }
            public OutputStream out() { return clientOut; }
            public void startTls(String host, int port) {}
            public void close() {
                try { toClient.close(); } catch (Exception ignored) {}
            }
            private void reply(String line) throws IOException {
                toClient.write((line + "\r\n").getBytes(StandardCharsets.UTF_8));
                toClient.flush();
            }
            private void serve() {
                try {
                    BufferedReader reader = new BufferedReader(
                            new InputStreamReader(fromClient, StandardCharsets.UTF_8));
                    reply("220-Fake FTP ready");
                    reply("220 Service ready");
                    String line;
                    while ((line = reader.readLine()) != null) {
                        commands.add(line);
                        String cmd = line.split(" ")[0].toUpperCase(Locale.ROOT);
                        String arg = line.length() > cmd.length()
                                ? line.substring(cmd.length() + 1) : "";
                        switch (cmd) {
                            case "USER": reply("331 Password required"); break;
                            case "PASS": reply("230 Logged in"); break;
                            case "TYPE": reply("200 Type set"); break;
                            case "SIZE": reply("213 " + file.length); break;
                            case "MDTM": reply("213 20260101120000"); break;
                            case "REST":
                                restOffset = Long.parseLong(arg.trim());
                                reply("350 Restarting at " + restOffset);
                                break;
                            case "EPSV":
                                dataPort = 40000 + (int) (Math.random() * 1000);
                                reply("229 Entering Extended Passive Mode (|||"
                                        + dataPort + "|)");
                                break;
                            case "PASV":
                                dataPort = 41000;
                                reply("227 Entering Passive Mode (127,0,0,1,160,40)");
                                break;
                            case "RETR": {
                                reply("150 Opening data connection");
                                DataChannel data = pendingData.get(dataPort);
                                // Wait for the client to connect data.
                                long deadline = System.currentTimeMillis() + 5000;
                                while (data == null
                                        && System.currentTimeMillis() < deadline) {
                                    Thread.sleep(5);
                                    data = pendingData.get(dataPort);
                                }
                                if (data != null) {
                                    data.serveFrom(file, (int) restOffset);
                                    pendingData.remove(dataPort);
                                }
                                reply("226 Transfer complete");
                                restOffset = 0;
                                break;
                            }
                            case "QUIT": reply("221 Bye"); return;
                            default: reply("502 Not implemented"); break;
                        }
                    }
                } catch (Exception ignored) {}
            }
        }

        final Map<Integer, DataChannel> pendingData = new ConcurrentHashMap<>();

        final class DataChannel implements Ftp.Channel {
            final PipedOutputStream toClient = new PipedOutputStream();
            final PipedInputStream clientIn;
            DataChannel(int port) throws IOException {
                clientIn = new PipedInputStream(toClient, 1 << 20);
                pendingData.put(port, this);
            }
            void serveFrom(byte[] data, int offset) {
                try {
                    // Client reads only its segment, then closes: a real
                    // server just stops sending.
                    int pos = offset;
                    while (pos < data.length) {
                        int chunk = Math.min(65536, data.length - pos);
                        toClient.write(data, pos, chunk);
                        pos += chunk;
                    }
                    toClient.flush();
                } catch (IOException ignored) {
                } finally {
                    try { toClient.close(); } catch (Exception ignored) {}
                }
            }
            public InputStream in() { return clientIn; }
            public OutputStream out() { return new ByteArrayOutputStream(); }
            public void startTls(String host, int port) {}
            public void close() {
                try { toClient.close(); } catch (Exception ignored) {}
            }
        }
    }

    static void testFtpFraming() throws Exception {
        check("ftp EPSV parse", Ftp.parseEpsvPort(
                "229 Entering Extended Passive Mode (|||6446|)") == 6446, "");
        String[] pasv = Ftp.parsePasv("227 Entering Passive Mode (192,168,1,5,19,136)");
        check("ftp PASV parse", pasv[0].equals("192.168.1.5")
                && pasv[1].equals(String.valueOf(19 * 256 + 136)), pasv[0] + ":" + pasv[1]);
        Ftp.FtpUrl url = Ftp.parseUrl("ftp://user:pass@ftp.ex.com:2121/dir/file.bin");
        check("ftp url parse", url.host.equals("ftp.ex.com") && url.port == 2121
                && url.username.equals("user") && url.password.equals("pass")
                && url.fileName().equals("file.bin") && !url.tls, "");
        Ftp.FtpUrl implicit = Ftp.parseUrl("ftps://ftp.ex.com:990/f.bin");
        check("ftps implicit by port", implicit.tls && implicit.implicitTls, "");
        Ftp.FtpUrl explicit = Ftp.parseUrl("ftps://ftp.ex.com/f.bin");
        check("ftps explicit default", explicit.tls && !explicit.implicitTls
                && explicit.port == 21, "");
    }

    static void testFtpDownload() throws Exception {
        byte[] file = new byte[2_500_000];
        new Random(3).nextBytes(file);
        FakeFtpServer server = new FakeFtpServer(file);
        Ftp.Probe probe = Ftp.probe(server, "ftp://ftp.ex.com:2121/file.bin",
                "", "");
        check("ftp probe size/mdtm/rest", probe.size == file.length
                && "20260101120000".equals(probe.mdtm) && probe.resumable, "");

        MemSink sink = new MemSink();
        Events events = new Events();
        Ftp.Runner runner = new Ftp.Runner("ftp://ftp.ex.com:2121/file.bin",
                server, sink, 4, 0, null, "", "", "", events);
        runner.start();
        runner.join(15_000);
        check("ftp multi-connection completes",
                events.outcome.equals("completed"), events.error);
        check("ftp bytes identical", Arrays.equals(file, sink.data),
                sink.data.length + " vs " + file.length);
        long restCommands = server.commands.stream()
                .filter(c -> c.startsWith("REST ") && !c.equals("REST 0")).count();
        check("ftp REST used per segment", restCommands >= 1,
                restCommands + " REST commands");

        // Resume: state says first segment done, sink already holds it.
        MemSink sink2 = new MemSink();
        sink2.writeAt(0, file, 0, 1_250_000);
        Map<String, String> state = new LinkedHashMap<>();
        state.put("size", String.valueOf(file.length));
        state.put("mdtm", "20260101120000");
        state.put("segments", "0:1250000:1250000;1250000:1250000:" + file.length);
        Events events2 = new Events();
        Ftp.Runner resumed = new Ftp.Runner("ftp://ftp.ex.com:2121/file.bin",
                server, sink2, 2, 0, null, "", "",
                Proto.encodeState(state), events2);
        resumed.start();
        resumed.join(15_000);
        check("ftp resume completes byte-identical",
                events2.outcome.equals("completed")
                        && Arrays.equals(file, sink2.data), events2.error);
    }

    static void testBencode() throws Exception {
        Map<String, Object> dict = new LinkedHashMap<>();
        dict.put("name", "test".getBytes(StandardCharsets.UTF_8));
        dict.put("length", 12345L);
        dict.put("list", Arrays.asList(1L, "two".getBytes(StandardCharsets.UTF_8)));
        byte[] encoded = Bencode.encode(dict);
        Map<String, Object> back = Bencode.dict(Bencode.decode(encoded));
        check("bencode round-trip", back != null
                && Bencode.num(back, "length", 0) == 12345
                && "test".equals(Bencode.str(back, "name"))
                && Bencode.list(back.get("list")).size() == 2, "");
        check("bencode sorted keys",
                new String(Bencode.encode(dict), StandardCharsets.UTF_8)
                        .startsWith("d6:length"), "");
        check("bencode binary string",
                Arrays.equals((byte[]) Bencode.decode(
                        Bencode.encode(new byte[]{0, 1, (byte) 0xff})),
                        new byte[]{0, 1, (byte) 0xff}), "");
        boolean rejected = false;
        try { Bencode.decode("i03e".getBytes(StandardCharsets.UTF_8)); }
        catch (IOException e) { rejected = true; }
        check("bencode rejects leading-zero int", rejected, "");
    }

    static byte[] makeTorrent(String name, long pieceLength, byte[] content,
                              List<String> trackers) {
        Map<String, Object> info = new LinkedHashMap<>();
        info.put("name", name.getBytes(StandardCharsets.UTF_8));
        info.put("piece length", pieceLength);
        info.put("length", (long) content.length);
        ByteArrayOutputStream pieces = new ByteArrayOutputStream();
        for (int off = 0; off < content.length; off += pieceLength) {
            int len = (int) Math.min(pieceLength, content.length - off);
            byte[] hash = Torrent.sha1(Arrays.copyOfRange(content, off, off + len));
            pieces.write(hash, 0, hash.length);
        }
        info.put("pieces", pieces.toByteArray());
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("info", info);
        if (!trackers.isEmpty()) {
            root.put("announce", trackers.get(0).getBytes(StandardCharsets.UTF_8));
            List<Object> tiers = new ArrayList<>();
            for (String tracker : trackers)
                tiers.add(Arrays.asList(tracker.getBytes(StandardCharsets.UTF_8)));
            root.put("announce-list", tiers);
        }
        return Bencode.encode(root);
    }

    static void testTorrentFixture() throws Exception {
        byte[] content = new byte[100_000];
        new Random(9).nextBytes(content);
        byte[] torrentBytes = makeTorrent("file.bin", 16384, content,
                Arrays.asList("udp://tracker.ex.com:6969/announce",
                        "https://tracker2.ex.com/announce"));
        Torrent.Meta meta = Torrent.parse(torrentBytes);
        check("torrent fixture parse", meta.name.equals("file.bin")
                && meta.totalSize == 100_000 && meta.pieceCount() == 7
                && meta.files.size() == 1 && !meta.v2Only, "");
        check("torrent trackers", meta.trackers().size() == 2, "");
        // Info hash is SHA-1 of the raw info dict.
        Bencode.Decoded decoded = Bencode.decodeFull(torrentBytes);
        check("torrent info hash",
                Arrays.equals(Torrent.sha1(decoded.infoRaw), meta.infoHash), "");
        check("torrent piece SHA-1 verify",
                Arrays.equals(Torrent.sha1(Arrays.copyOfRange(content, 0, 16384)),
                        meta.pieceHashes.get(0)), "");

        // Multi-file fixture.
        Map<String, Object> info = new LinkedHashMap<>();
        info.put("name", "bundle".getBytes(StandardCharsets.UTF_8));
        info.put("piece length", 16384L);
        List<Object> files = new ArrayList<>();
        for (String[] entry : new String[][]{{"a.txt", "100"}, {"dir/b.txt", "200"}}) {
            Map<String, Object> file = new LinkedHashMap<>();
            file.put("length", Long.parseLong(entry[1]));
            List<Object> path = new ArrayList<>();
            for (String part : entry[0].split("/"))
                path.add(part.getBytes(StandardCharsets.UTF_8));
            file.put("path", path);
            files.add(file);
        }
        info.put("files", files);
        info.put("pieces", Torrent.sha1(new byte[300]));
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("info", info);
        Torrent.Meta multi = Torrent.parse(Bencode.encode(root));
        check("torrent multi-file", multi.files.size() == 2
                && multi.files.get(1).path.equals("dir/b.txt")
                && multi.files.get(1).offset == 100
                && multi.totalSize == 300, "");

        // v2-only: parsed for display, flagged.
        Map<String, Object> v2Info = new LinkedHashMap<>();
        v2Info.put("name", "v2file".getBytes(StandardCharsets.UTF_8));
        v2Info.put("meta version", 2L);
        v2Info.put("piece length", 16384L);
        Map<String, Object> tree = new LinkedHashMap<>();
        Map<String, Object> leaf = new LinkedHashMap<>();
        Map<String, Object> attrs = new LinkedHashMap<>();
        attrs.put("length", 5000L);
        leaf.put("", attrs);
        tree.put("v2file", leaf);
        v2Info.put("file tree", tree);
        Map<String, Object> v2Root = new LinkedHashMap<>();
        v2Root.put("info", v2Info);
        Torrent.Meta v2 = Torrent.parse(Bencode.encode(v2Root));
        check("torrent v2-only parsed+flagged", v2.v2Only && v2.metaVersion == 2
                && v2.totalSize == 5000 && v2.infoHashV2 != null, "");
    }

    static void testMagnet() throws Exception {
        String hash = "0123456789abcdef0123456789abcdef01234567";
        Torrent.Magnet magnet = Torrent.parseMagnet(
                "magnet:?xt=urn:btih:" + hash + "&dn=My%20File"
                + "&tr=udp%3A%2F%2Ftracker.ex.com%3A6969%2Fannounce"
                + "&tr=https%3A%2F%2Ft2.ex.com%2Fannounce&xl=12345"
                + "&x.pe=1.2.3.4:6881");
        check("magnet parse", Proto.hex(magnet.infoHash).equals(hash)
                && magnet.name.equals("My File")
                && magnet.trackers.size() == 2
                && magnet.exactLength == 12345
                && magnet.peers.size() == 1, "");
        // Base32 info-hash (32 chars).
        byte[] raw = Proto.unhex(hash);
        String alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567";
        StringBuilder base32 = new StringBuilder();
        int buffer = 0, bits = 0;
        for (byte b : raw) {
            buffer = (buffer << 8) | (b & 0xff);
            bits += 8;
            while (bits >= 5) {
                base32.append(alphabet.charAt((buffer >> (bits - 5)) & 31));
                bits -= 5;
            }
        }
        Torrent.Magnet b32 = Torrent.parseMagnet(
                "magnet:?xt=urn:btih:" + base32);
        check("magnet base32 hash", Arrays.equals(b32.infoHash, raw),
                base32.toString());
    }

    static void testPicker() throws Exception {
        byte[] content = new byte[16384 * 6];
        new Random(5).nextBytes(content);
        Torrent.Meta meta = Torrent.parse(makeTorrent("f", 16384, content, Arrays.asList()));
        Torrent.Picker picker = new Torrent.Picker(meta, new int[]{1},
                new Random(1));
        byte[] have = Torrent.newBitfield(6);
        byte[] peerAll = Torrent.newBitfield(6);
        for (int i = 0; i < 6; i++) Torrent.setPiece(peerAll, i);
        // Availability: piece 3 rarest.
        picker.availability[0] = 5; picker.availability[1] = 5;
        picker.availability[2] = 5; picker.availability[3] = 1;
        picker.availability[4] = 5; picker.availability[5] = 5;
        int picked = picker.pick(have, peerAll, new boolean[6], false);
        check("picker rarest-first", picked == 3, "picked " + picked);
        // In-flight exclusion and endgame duplicates.
        boolean[] inFlight = new boolean[6];
        inFlight[3] = true;
        int picked2 = picker.pick(have, peerAll, inFlight, false);
        check("picker skips in-flight", picked2 != 3, "picked " + picked2);
        int picked3 = picker.pick(have, peerAll, inFlight, true);
        check("picker endgame allows duplicate", picked3 == 3, "picked " + picked3);
        // Skipped file: nothing wanted.
        Torrent.Picker skip = new Torrent.Picker(meta, new int[]{0});
        check("picker skip file", skip.wantedCount() == 0
                && skip.pick(have, peerAll, null, false) == -1, "");
        // Downloaded bytes accounting.
        Torrent.setPiece(have, 0);
        Torrent.setPiece(have, 1);
        check("picker downloaded bytes",
                picker.downloadedBytes(have) == 32768, "");
    }

    static void testPeerExchange() throws Exception {
        byte[] content = new byte[16384 * 2 + 100];
        new Random(11).nextBytes(content);
        Torrent.Meta meta = Torrent.parse(makeTorrent("f.bin", 16384, content,
                Arrays.asList()));
        PipedOutputStream aToB = new PipedOutputStream();
        PipedInputStream bIn = new PipedInputStream(aToB, 1 << 20);
        PipedOutputStream bToA = new PipedOutputStream();
        PipedInputStream aIn = new PipedInputStream(bToA, 1 << 20);
        PeerWire.Session a = new PeerWire.Session(aIn, aToB);
        PeerWire.Session b = new PeerWire.Session(bIn, bToA);
        byte[] peerIdA = new byte[20], peerIdB = new byte[20];
        Arrays.fill(peerIdA, (byte) 'A');
        Arrays.fill(peerIdB, (byte) 'B');
        a.sendHandshake(meta.infoHash, peerIdA);
        b.sendHandshake(meta.infoHash, peerIdB);
        PeerWire.Handshake ha = PeerWire.readHandshake(a.in);
        PeerWire.Handshake hb = PeerWire.readHandshake(b.in);
        check("peer handshake", Arrays.equals(ha.infoHash, meta.infoHash)
                && ha.extensions && hb.extensions, "");
        a.sendExtensionHandshake(meta.infoRaw.length, 4240);
        b.sendExtensionHandshake(meta.infoRaw.length, 4241);
        PeerWire.Message extA = a.readMessage();
        PeerWire.Message extB = b.readMessage();
        a.parseExtensionHandshake(extA.payload);
        b.parseExtensionHandshake(extB.payload);
        check("peer extension handshake",
                a.extensionId("ut_metadata") == PeerWire.UT_METADATA
                        && a.peerMetadataSize == meta.infoRaw.length, "");
        // B is the seeder: bitfield all pieces, unchoke. A requests piece 0.
        byte[] bitfield = Torrent.newBitfield(meta.pieceCount());
        for (int i = 0; i < meta.pieceCount(); i++) Torrent.setPiece(bitfield, i);
        b.sendBitfield(bitfield);
        b.sendUnchoke();
        a.sendInterested();
        PeerWire.Message bf = a.readMessage();
        PeerWire.Message unchoke = a.readMessage();
        PeerWire.Message interested = b.readMessage();
        check("peer bitfield/unchoke/interested",
                bf.id == PeerWire.BITFIELD && unchoke.id == PeerWire.UNCHOKE
                        && interested.id == PeerWire.INTERESTED, "");
        a.sendRequest(0, 0, PeerWire.BLOCK_SIZE);
        PeerWire.Message request = b.readMessage();
        check("peer request", request.id == PeerWire.REQUEST
                && request.piece() == 0 && request.length() == PeerWire.BLOCK_SIZE, "");
        b.sendPiece(0, 0, content, 0, PeerWire.BLOCK_SIZE);
        PeerWire.Message piece = a.readMessage();
        byte[] block = Arrays.copyOfRange(piece.payload, 8, piece.payload.length);
        check("peer piece + SHA-1 verify", piece.id == PeerWire.PIECE
                && Arrays.equals(Torrent.sha1(block), meta.pieceHashes.get(0)), "");
        a.sendHave(0);
        a.sendKeepalive();
        PeerWire.Message haveMsg = b.readMessage();
        PeerWire.Message keepalive = b.readMessage();
        check("peer have + keepalive", haveMsg.id == PeerWire.HAVE
                && haveMsg.piece() == 0 && keepalive.id == -1, "");
        // PEX round-trip.
        List<byte[]> added = Arrays.asList(
                PeerWire.compactPeer("1.2.3.4", 6881),
                PeerWire.compactPeer("5.6.7.8", 51413));
        a.sendPex(added, null);
        PeerWire.Message pex = b.readMessage();
        PeerWire.Extended parsed = PeerWire.parseExtended(pex.payload);
        List<String> peers = PeerWire.parseCompactPeers(
                Bencode.bytes(parsed.dict, "added"));
        check("peer ut_pex", peers.size() == 2
                && peers.get(0).equals("1.2.3.4:6881")
                && peers.get(1).equals("5.6.7.8:51413"), peers.toString());
    }

    static void testMetadataExchange() throws Exception {
        byte[] content = new byte[5000];
        new Random(13).nextBytes(content);
        Torrent.Meta meta = Torrent.parse(makeTorrent("meta.bin", 16384, content,
                Arrays.asList()));
        PipedOutputStream aToB = new PipedOutputStream();
        PipedInputStream bIn = new PipedInputStream(aToB, 1 << 20);
        PipedOutputStream bToA = new PipedOutputStream();
        PipedInputStream aIn = new PipedInputStream(bToA, 1 << 20);
        PeerWire.Session a = new PeerWire.Session(aIn, aToB);
        PeerWire.Session b = new PeerWire.Session(bIn, bToA);
        a.peerExtensions.put("ut_metadata", PeerWire.UT_METADATA);
        b.peerExtensions.put("ut_metadata", PeerWire.UT_METADATA);
        a.sendMetadataRequest(0);
        PeerWire.Message request = b.readMessage();
        PeerWire.Extended parsedRequest = PeerWire.parseExtended(request.payload);
        check("ut_metadata request", Bencode.num(parsedRequest.dict, "msg_type", -1) == 0
                && Bencode.num(parsedRequest.dict, "piece", -1) == 0, "");
        b.sendMetadataData(0, meta.infoRaw.length, meta.infoRaw);
        PeerWire.Message data = a.readMessage();
        PeerWire.Extended parsedData = PeerWire.parseExtended(data.payload);
        check("ut_metadata data verifies",
                Bencode.num(parsedData.dict, "msg_type", -1) == 1
                        && Arrays.equals(Torrent.sha1(parsedData.tail), meta.infoHash)
                        && Torrent.parseInfo(parsedData.tail).name.equals("meta.bin"), "");
    }

    static void testUdpTracker() throws Exception {
        Trackers.Announce announce = new Trackers.Announce();
        announce.infoHash = new byte[20];
        announce.peerId = new byte[20];
        announce.port = 4240;
        announce.left = 1000;
        announce.event = "started";
        byte[] connect = Trackers.udpConnectRequest(0x12345678);
        check("udp tracker connect packet", connect.length == 16
                && Trackers.getLong(connect, 0) == Trackers.UDP_CONNECTION_ID
                && Trackers.getInt(connect, 8) == 0
                && Trackers.getInt(connect, 12) == 0x12345678, "");
        byte[] connectReply = new byte[16];
        Trackers.putInt(connectReply, 0, 0);
        Trackers.putInt(connectReply, 4, 0x12345678);
        Trackers.putLong(connectReply, 8, 0x1122334455667788L);
        check("udp tracker connect reply",
                Trackers.parseUdpConnectResponse(connectReply, 0x12345678)
                        == 0x1122334455667788L, "");
        byte[] announcePacket = Trackers.udpAnnounceRequest(
                0x1122334455667788L, 99, announce);
        check("udp tracker announce packet", announcePacket.length == 98
                && Trackers.getInt(announcePacket, 8) == 1
                && Trackers.getLong(announcePacket, 64) == 1000
                && Trackers.getInt(announcePacket, 80) == 2
                && ((announcePacket[96] & 0xff) << 8 | (announcePacket[97] & 0xff)) == 4240, "");
        byte[] reply = new byte[20 + 12];
        Trackers.putInt(reply, 0, 1);
        Trackers.putInt(reply, 4, 99);
        Trackers.putInt(reply, 8, 1800);
        Trackers.putInt(reply, 12, 5);
        Trackers.putInt(reply, 16, 10);
        System.arraycopy(PeerWire.compactPeer("9.9.9.9", 6881), 0, reply, 20, 6);
        System.arraycopy(PeerWire.compactPeer("8.8.8.8", 51413), 0, reply, 26, 6);
        Trackers.Response response = Trackers.parseUdpAnnounceResponse(reply, 99);
        check("udp tracker announce reply", response.interval == 1800
                && response.complete == 10 && response.incomplete == 5
                && response.peers.size() == 2
                && response.peers.get(0).equals("9.9.9.9:6881"), "");
    }

    static void testHttpTracker() throws Exception {
        Trackers.Announce announce = new Trackers.Announce();
        announce.infoHash = Proto.unhex("0123456789abcdef0123456789abcdef01234567");
        announce.peerId = "-PR0300-123456789012".getBytes(StandardCharsets.US_ASCII);
        announce.port = 4240;
        announce.left = 500;
        announce.event = "started";
        String url = Trackers.httpAnnounceUrl("https://t.ex.com/announce", announce);
        check("http tracker url", url.contains("info_hash=%01%23E")
                && url.contains("compact=1") && url.contains("event=started")
                && url.contains("port=4240"), url);
        Map<String, Object> dict = new LinkedHashMap<>();
        dict.put("interval", 900L);
        dict.put("complete", 3L);
        dict.put("incomplete", 2L);
        ByteArrayOutputStream compact = new ByteArrayOutputStream();
        compact.write(PeerWire.compactPeer("1.1.1.1", 6881));
        compact.write(PeerWire.compactPeer("2.2.2.2", 6882));
        dict.put("peers", compact.toByteArray());
        Trackers.Response response = Trackers.parseHttpResponse(Bencode.encode(dict));
        check("http tracker compact peers", response.interval == 900
                && response.peers.size() == 2
                && response.peers.get(1).equals("2.2.2.2:6882"), "");
        Map<String, Object> dictPeers = new LinkedHashMap<>();
        Map<String, Object> peer = new LinkedHashMap<>();
        peer.put("ip", "3.3.3.3".getBytes(StandardCharsets.UTF_8));
        peer.put("port", 9999L);
        dictPeers.put("peers", Arrays.asList(peer));
        Trackers.Response dictResponse = Trackers.parseHttpResponse(
                Bencode.encode(dictPeers));
        check("http tracker dictionary peers",
                dictResponse.peers.equals(Arrays.asList("3.3.3.3:9999")), "");
    }

    static void testDht() throws Exception {
        // KRPC codec.
        Map<String, Object> args = new LinkedHashMap<>();
        args.put("id", new byte[20]);
        args.put("target", new byte[20]);
        byte[] query = Dht.query("aa", "find_node", args);
        Map<String, Object> decoded = Bencode.dict(Bencode.decode(query));
        check("dht KRPC query codec", "q".equals(Bencode.str(decoded, "y"))
                && "find_node".equals(Bencode.str(decoded, "q"))
                && "aa".equals(Bencode.str(decoded, "t")), "");
        // Compact nodes.
        Dht.Node node = new Dht.Node(new byte[20], "1.2.3.4", 6881);
        List<Dht.Node> parsed = Dht.parseCompactNodes(
                Dht.compactNodes(Arrays.asList(node)));
        check("dht compact nodes", parsed.size() == 1
                && parsed.get(0).host.equals("1.2.3.4")
                && parsed.get(0).port == 6881, "");
        // Bucket index / distance.
        byte[] own = new byte[20];
        byte[] far = new byte[20]; far[0] = (byte) 0x80;
        byte[] near = new byte[20]; near[19] = 1;
        check("dht bucket index", Dht.bucketIndex(own, far) == 0
                && Dht.bucketIndex(own, near) == 159, "");
        check("dht distance order",
                Dht.compareDistance(own, near, far) < 0, "");

        // Two in-process DHT nodes exchanging ping/find_node/get_peers.
        InProcessDhtTransport transportA = new InProcessDhtTransport("10.0.0.1");
        InProcessDhtTransport transportB = new InProcessDhtTransport("10.0.0.2");
        transportA.peer = transportB;
        transportB.peer = transportA;
        Dht a = new Dht(transportA);
        Dht b = new Dht(transportB);
        a.start();
        b.start();
        try {
            a.addNode(new Dht.Node(b.ownId, "10.0.0.2", 6881));
            b.addNode(new Dht.Node(a.ownId, "10.0.0.1", 6881));
            byte[] infoHash = Torrent.sha1("some torrent".getBytes(StandardCharsets.UTF_8));
            // B announces itself as a peer for the info hash via A.
            Dht.LookupResult fromB = b.lookup(infoHash, false);
            check("dht get_peers returns token",
                    !fromB.tokens.isEmpty(), fromB.tokens.size() + " tokens");
            // Announce through the token, then A should hand the peer out.
            for (Map.Entry<Dht.Node, byte[]> entry : fromB.tokens.entrySet()) {
                Map<String, Object> announceArgs = new LinkedHashMap<>();
                announceArgs.put("info_hash", infoHash);
                announceArgs.put("port", 51413L);
                announceArgs.put("token", entry.getValue());
                announceArgs.put("id", b.ownId);
                transportB.send("10.0.0.1", 6881,
                        Dht.query("zz", "announce_peer", announceArgs));
            }
            Thread.sleep(300);
            Dht.LookupResult fromA = a.lookup(infoHash, false);
            check("dht announce + get_peers round-trip",
                    fromA.peers.contains("10.0.0.2:51413"),
                    fromA.peers.toString());
            check("dht routing table learned nodes",
                    a.nodeCount() >= 1 && b.nodeCount() >= 1,
                    a.nodeCount() + "/" + b.nodeCount());
        } finally {
            a.stop();
            b.stop();
        }
    }

    static final class InProcessDhtTransport implements Dht.Transport {
        final String host;
        InProcessDhtTransport peer;
        final BlockingQueue<Dht.Packet> inbox = new LinkedBlockingQueue<>();
        InProcessDhtTransport(String host) { this.host = host; }
        public void send(String targetHost, int port, byte[] packet) {
            Dht.Packet p = new Dht.Packet();
            p.host = host;
            p.port = 6881;
            p.data = packet;
            peer.inbox.offer(p);
        }
        public Dht.Packet receive(int timeoutMs) throws IOException {
            try {
                return inbox.poll(timeoutMs, TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                return null;
            }
        }
        public void close() {}
    }

    static void testPortMap() {
        byte[] request = PortMap.natPmpMapRequest(4240, 4240, 7200);
        check("nat-pmp request", request.length == 12 && request[1] == 2
                && ((request[4] & 0xff) << 8 | (request[5] & 0xff)) == 4240, "");
        byte[] reply = new byte[16];
        reply[1] = (byte) 130;
        reply[10] = (byte) (4240 >> 8);
        reply[11] = (byte) 4240;
        try {
            check("nat-pmp reply", PortMap.parseNatPmpMapResponse(reply) == 4240, "");
        } catch (Exception e) {
            check("nat-pmp reply", false, e.getMessage());
        }
        String xml = "<root><device><serviceList><service>"
                + "<serviceType>urn:schemas-upnp-org:service:WANIPConnection:1</serviceType>"
                + "<controlURL>/ctl/IPConn</controlURL></service>"
                + "</serviceList></device></root>";
        check("upnp control url",
                "http://192.168.1.1:5000/ctl/IPConn".equals(
                        PortMap.controlUrlOf(xml, "http://192.168.1.1:5000/rootDesc.xml")), "");
        check("upnp soap", PortMap.addPortMappingSoap(4240, "192.168.1.5", 4240, "Prism")
                .contains("<NewExternalPort>4240</NewExternalPort>"), "");
        check("ssdp location", "http://192.168.1.1/rootDesc.xml".equals(
                PortMap.locationOf("HTTP/1.1 200 OK\r\nLOCATION: http://192.168.1.1/rootDesc.xml\r\n\r\n")), "");
    }
}
