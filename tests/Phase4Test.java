import com.sepehr.prism.media.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.zip.*;

/**
 * Phase 4 tests, in-process only: yt-dlp JSON parsing + format/quality
 * selection, playlist parsing, SponsorBlock segment math, ffmpeg/yt-dlp
 * command construction, convert/shrink planning, zip round-trip,
 * tar/tar.gz extraction fixtures, archive detection, template rendering.
 * The arm64 ffmpeg/yt-dlp binaries cannot run in this VM; build.sh
 * verifies their SHA-256 + ELF arch and packages them as native libs.
 */
public class Phase4Test {
    static int failures = 0, checks = 0;

    static void check(String name, boolean ok, String detail) {
        checks++;
        System.out.println((ok ? "PASS " : "FAIL ") + name
                + (detail == null || detail.isEmpty() ? "" : " — " + detail));
        if (!ok) failures++;
    }

    static final String YT_JSON = "{"
            + "\"id\":\"aqz-KE-bpKQ\",\"title\":\"Big Buck Bunny\","
            + "\"uploader\":\"Blender\",\"channel\":\"Blender\","
            + "\"webpage_url\":\"https://www.youtube.com/watch?v=aqz-KE-bpKQ\","
            + "\"extractor_key\":\"Youtube\",\"duration\":596,"
            + "\"thumbnail\":\"https://i.ytimg.com/vi/aqz-KE-bpKQ/maxres.jpg\","
            + "\"upload_date\":\"20140101\",\"description\":\"desc\","
            + "\"chapters\":[{\"start_time\":0,\"end_time\":60,\"title\":\"Intro\"},"
            + "{\"start_time\":60,\"end_time\":596,\"title\":\"Main\"}],"
            + "\"subtitles\":{\"en\":[{\"ext\":\"vtt\",\"url\":\"https://x/en.vtt\"},"
            + "{\"ext\":\"json3\",\"url\":\"https://x/en.json3\"}],"
            + "\"fa\":[{\"ext\":\"srt\",\"url\":\"https://x/fa.srt\"}]},"
            + "\"automatic_captions\":{\"en\":[{\"ext\":\"vtt\",\"url\":\"https://x/en-auto.vtt\"}]},"
            + "\"formats\":["
            + "{\"format_id\":\"137\",\"url\":\"https://gv/v137\",\"ext\":\"mp4\","
            + "\"protocol\":\"https\",\"vcodec\":\"avc1.640028\",\"acodec\":\"none\","
            + "\"width\":1920,\"height\":1080,\"fps\":30,\"tbr\":4500,"
            + "\"filesize\":335000000,"
            + "\"http_headers\":{\"User-Agent\":\"UA137\"}},"
            + "{\"format_id\":\"248\",\"url\":\"https://gv/v248\",\"ext\":\"webm\","
            + "\"protocol\":\"https\",\"vcodec\":\"vp9\",\"acodec\":\"none\","
            + "\"width\":1920,\"height\":1080,\"fps\":30,\"tbr\":2600},"
            + "{\"format_id\":\"136\",\"url\":\"https://gv/v136\",\"ext\":\"mp4\","
            + "\"protocol\":\"https\",\"vcodec\":\"avc1.4d401f\",\"acodec\":\"none\","
            + "\"width\":1280,\"height\":720,\"fps\":30,\"tbr\":2200},"
            + "{\"format_id\":\"22\",\"url\":\"https://gv/v22\",\"ext\":\"mp4\","
            + "\"protocol\":\"https\",\"vcodec\":\"avc1.64001F\","
            + "\"acodec\":\"mp4a.40.2\",\"width\":1280,\"height\":720,"
            + "\"fps\":30,\"tbr\":2000},"
            + "{\"format_id\":\"140\",\"url\":\"https://gv/a140\",\"ext\":\"m4a\","
            + "\"protocol\":\"https\",\"vcodec\":\"none\","
            + "\"acodec\":\"mp4a.40.2\",\"abr\":128,\"tbr\":128,"
            + "\"filesize\":9500000},"
            + "{\"format_id\":\"251\",\"url\":\"https://gv/a251\",\"ext\":\"webm\","
            + "\"protocol\":\"https\",\"vcodec\":\"none\",\"acodec\":\"opus\","
            + "\"abr\":160,\"tbr\":160},"
            + "{\"format_id\":\"sb0\",\"url\":\"https://gv/sb\",\"ext\":\"mhtml\","
            + "\"protocol\":\"mhtml\",\"vcodec\":\"none\",\"acodec\":\"none\","
            + "\"format_note\":\"storyboard\"}"
            + "]}";

    public static void main(String[] args) throws Exception {
        testParseAndChoices();
        testPlaylist();
        testSponsorBlock();
        testFfmpegCommands();
        testYtDlpCommands();
        testConvertShrink();
        testArchive();
        testTemplateAndSubs();
        System.out.println(checks + " checks, " + failures + " failures");
        System.out.println(failures == 0 ? "ALL TESTS PASSED"
                : failures + " TEST(S) FAILED");
        System.exit(failures == 0 ? 0 : 1);
    }

    static void testParseAndChoices() {
        Video.Info info = Video.parse(YT_JSON);
        check("parse title/id", info.title.equals("Big Buck Bunny")
                && info.id.equals("aqz-KE-bpKQ"), info.title);
        check("parse formats", info.formats.size() == 7, "" + info.formats.size());
        check("storyboard unusable", !info.formatById("sb0").usable(), "");
        check("chapters parsed", info.chapters.size() == 2
                && info.chapters.get(1).title.equals("Main"), "");
        check("subtitles vtt preferred", info.subtitles.size() == 3, ""
                + info.subtitles.size());
        List<Video.Choice> choices = Video.choices(info, "mp4", "");
        check("choices buckets", choices.size() == 6, "" + choices.size());
        check("1080p first h264 for mp4", choices.get(0).height == 1080
                && choices.get(0).videoFormatId.equals("137"),
                choices.get(0).label);
        check("1080p paired aac audio", choices.get(0).audioFormatId.equals("140"),
                choices.get(0).audioFormatId);
        check("1080p accelerable", choices.get(0).accelerable, "");
        check("720p separate before muxed",
                choices.get(1).videoFormatId.equals("136"),
                choices.get(1).videoFormatId);
        int def = Video.defaultChoice(choices, 720, false, "m4a");
        check("quality cap 720", choices.get(def).height == 720,
                choices.get(def).label);
        int defBest = Video.defaultChoice(choices, 0, false, "m4a");
        check("best quality", choices.get(defBest).height == 1080, "");
        int defAudio = Video.defaultChoice(choices, 1080, true, "mp3");
        check("audio-only mp3 default",
                choices.get(defAudio).audioFormat.equals("mp3")
                        && choices.get(defAudio).audioBitrateKbps == 320,
                choices.get(defAudio).label);
        long mp3Est = choices.get(defAudio).estSize;
        check("mp3 size estimate", mp3Est == 320_000L / 8 * 596, "" + mp3Est);
        // WebM container prefers VP9; H.264-only bucket falls back to MKV.
        List<Video.Choice> webm = Video.choices(info, "webm", "");
        check("webm prefers vp9", webm.get(0).videoFormatId.equals("248"),
                webm.get(0).label);
        // Preferred codec wins.
        List<Video.Choice> vp9 = Video.choices(info, "mp4", "vp9");
        check("preferred codec vp9", vp9.get(0).videoFormatId.equals("248"), "");
        // DRM: all formats drm -> no choices.
        String drmJson = YT_JSON.replace("\"protocol\":\"https\"",
                "\"protocol\":\"https\",\"has_drm\":true");
        Video.Info drm = Video.parse(drmJson);
        check("drm no choices", drm.hasDrm
                && Video.choices(drm, "mp4", "").isEmpty(), "");
    }

    static void testPlaylist() {
        String json = "{\"_type\":\"playlist\",\"id\":\"PL1\","
                + "\"title\":\"My List\",\"extractor_key\":\"Youtube\","
                + "\"entries\":["
                + "{\"id\":\"aaa\",\"title\":\"One\",\"duration\":61,"
                + "\"url\":\"https://www.youtube.com/watch?v=aaa\"},"
                + "{\"id\":\"bbb\",\"title\":\"Two\",\"duration\":62},"
                + "null]}";
        Video.Info info = Video.parse(json);
        check("playlist detected", info.playlist && info.entries.size() == 2,
                "" + info.entries.size());
        check("playlist entry url synthesized",
                info.entries.get(1).url.endsWith("watch?v=bbb"),
                info.entries.get(1).url);
        check("playlist title", info.playlistTitle.equals("My List"), "");
    }

    static void testSponsorBlock() {
        String id = "aqz-KE-bpKQ";
        String prefix = SponsorBlock.sha256Hex(id).substring(0, 4);
        String url = SponsorBlock.requestUrl(null, id,
                SponsorBlock.DEFAULT_CATEGORIES);
        check("sponsor hash-prefix url", url.contains("/api/skipSegments/" + prefix)
                && url.contains("categories="), url);
        String json = "[{\"videoID\":\"" + id + "\",\"segments\":["
                + "{\"segment\":[10,20],\"category\":\"sponsor\","
                + "\"actionType\":\"skip\"},"
                + "{\"segment\":[15,25],\"category\":\"selfpromo\","
                + "\"actionType\":\"skip\"}]},"
                + "{\"videoID\":\"other\",\"segments\":["
                + "{\"segment\":[0,5],\"category\":\"sponsor\"}]}]";
        List<SponsorBlock.Segment> segs = SponsorBlock.parse(json, id);
        check("sponsor parse filtered", segs.size() == 2, "" + segs.size());
        List<double[]> keep = SponsorBlock.keepRanges(segs, 100);
        check("sponsor keep ranges merged overlap", keep.size() == 2
                && keep.get(0)[0] == 0 && keep.get(0)[1] == 10
                && keep.get(1)[0] == 25 && keep.get(1)[1] == 100,
                keep.size() + " ranges");
        List<Video.Chapter> chapters = Arrays.asList(
                new Video.Chapter(0, 60, "Intro"),
                new Video.Chapter(60, 100, "Main"));
        List<Video.Chapter> marked = SponsorBlock.mergeIntoChapters(
                chapters, segs, 100);
        boolean hasSponsor = false, splitsIntro = false;
        for (Video.Chapter c : marked) {
            if (c.title.startsWith("[SponsorBlock]:")) hasSponsor = true;
            if (c.title.equals("Intro") && c.end == 10) splitsIntro = true;
        }
        check("sponsor mark chapters", hasSponsor && splitsIntro,
                marked.size() + " chapters");
        String direct = "[{\"segment\":[1,2],\"category\":\"intro\"}]";
        check("sponsor direct shape",
                SponsorBlock.parse(direct, id).size() == 1, "");
    }

    static void testFfmpegCommands() {
        Ffmpeg.MuxSpec spec = new Ffmpeg.MuxSpec();
        spec.videoPath = "/w/video.mp4";
        spec.audioPath = "/w/audio.m4a";
        spec.subtitlePaths = Arrays.asList("/w/sub.fa.srt");
        spec.subtitleLangs = Arrays.asList("fa");
        spec.thumbnailPath = "/w/thumb.jpg";
        spec.metadataPath = "/w/meta.ffmeta";
        spec.container = "mp4";
        spec.outputPath = "/w/out.mp4";
        String mux = String.join(" ", Ffmpeg.muxArgs(spec));
        check("mux maps", mux.contains("-map 0:v:0") && mux.contains("-map 1:a:0")
                && mux.contains("-c copy"), mux);
        check("mux subtitle mov_text + lang", mux.contains("-c:s mov_text")
                && mux.contains("language=fas"), mux);
        check("mux attached pic + faststart",
                mux.contains("attached_pic") && mux.contains("+faststart"), mux);
        check("mux metadata/chapters", mux.contains("-map_metadata")
                && mux.contains("-map_chapters"), mux);
        spec.container = "mkv";
        String mkv = String.join(" ", Ffmpeg.muxArgs(spec));
        check("mkv attach cover", mkv.contains("-attach /w/thumb.jpg")
                && mkv.contains("mimetype=image/jpeg"), mkv);
        String mp3 = String.join(" ", Ffmpeg.audioArgs("/w/a.webm", "opus",
                "mp3", 320, "/w/t.jpg", null, "/w/o.mp3"));
        check("mp3 320k id3", mp3.contains("libmp3lame")
                && mp3.contains("-b:a 320k") && mp3.contains("-id3v2_version 3"),
                mp3);
        String m4aCopy = String.join(" ", Ffmpeg.audioArgs("/w/a.m4a",
                "mp4a.40.2", "m4a", 0, null, null, "/w/o.m4a"));
        check("m4a copy when aac", m4aCopy.contains("-c:a copy"), m4aCopy);
        String meta = Ffmpeg.ffmetadata("T=tle", "Artist", "20240101",
                "https://x", "desc",
                Arrays.asList(new Video.Chapter(0, 60, "Intro")));
        check("ffmetadata escapes + chapter", meta.startsWith(";FFMETADATA1")
                && meta.contains("title=T\\=tle") && meta.contains("[CHAPTER]")
                && meta.contains("END=60000"), meta.replace("\n", "|"));
        String trim = String.join(" ", Ffmpeg.trimArgs("/w/in.mp4", 83, 165,
                "/w/out.mp4"));
        check("trim args", trim.contains("-ss 83.000") && trim.contains("-t 82.000")
                && trim.contains("-c copy"), trim);
        String cut = String.join(" ", Ffmpeg.cutRangesArgs("/w/in.mp4",
                Arrays.asList(new double[]{0, 10}, new double[]{25, 100}),
                "/w/out.mp4"));
        check("sponsor cut filter", cut.contains("concat=n=2")
                && cut.contains("trim=start=25.000:end=100.000"), cut);
        check("progress parse", Ffmpeg.progressSeconds("out_time_us=1500000") == 1.5,
                "");
    }

    static void testYtDlpCommands() {
        Video.Info info = Video.parse(YT_JSON);
        List<Video.Choice> choices = Video.choices(info, "mp4", "");
        YtDlp.Context ctx = new YtDlp.Context();
        ctx.ffmpegDir = "/native";
        ctx.jsRuntimePath = "/native/libqjs.so";
        ctx.cookies = "SID=abc";
        ctx.cookieFile = "/w/cookies.txt";
        com.sepehr.prism.core.ProxySpec proxy =
                new com.sepehr.prism.core.ProxySpec();
        proxy.mode = "socks5"; proxy.host = "127.0.0.1"; proxy.port = 1080;
        proxy.username = "u"; proxy.password = "p@ss";
        ctx.proxy = proxy;
        String probe = String.join(" ", YtDlp.probeArgs(ctx,
                "https://www.youtube.com/watch?v=aqz-KE-bpKQ", false));
        check("probe args", probe.contains("-J --flat-playlist --no-playlist")
                && probe.contains("--ffmpeg-location /native")
                && probe.contains("--js-runtimes quickjs:/native/libqjs.so")
                && probe.contains("--cookies /w/cookies.txt"), probe);
        check("proxy arg socks5 auth", probe.contains(
                "--proxy socks5://u:p%40ss@127.0.0.1:1080"), probe);
        YtDlp.Options opts = new YtDlp.Options();
        opts.embedSubtitles = true; opts.writeSubtitles = true;
        opts.sponsorblock = "remove";
        String dl = String.join(" ", YtDlp.downloadArgs(ctx,
                info.webpageUrl, choices.get(0), opts));
        check("download format selector", dl.contains("-f 137+140/")
                && dl.contains("--merge-output-format mp4"), dl);
        check("download subs+sponsor", dl.contains("--embed-subs")
                && dl.contains("--write-subs")
                && dl.contains("--sponsorblock-remove sponsor,selfpromo,interaction"),
                dl);
        check("download progress templates", dl.contains("PRISM %(progress)j")
                && dl.contains("PRISMFILE %(filepath)s"), dl);
        Video.Choice mp3 = choices.get(2);
        String audio = String.join(" ", YtDlp.downloadArgs(ctx,
                info.webpageUrl, mp3, new YtDlp.Options()));
        check("mp3 download args", audio.contains("-x --audio-format mp3")
                && audio.contains("--audio-quality 320K"), audio);
        YtDlp.Progress p = YtDlp.parseProgressLine(
                "PRISM {\"downloaded_bytes\":50,\"total_bytes\":200,"
                        + "\"speed\":1024,\"eta\":3,\"status\":\"downloading\"}");
        check("progress line parse", p != null && p.percent == 25.0
                && p.downloaded == 50, p == null ? "null" : "" + p.percent);
        YtDlp.Progress f = YtDlp.parseProgressLine("PRISMFILE /w/out.mp4");
        check("prismfile parse", f != null && f.filename.equals("/w/out.mp4"), "");
        String cookies = YtDlp.cookieFileContent(
                "https://www.youtube.com/watch?v=x", "SID=abc; HSID=def");
        check("cookie file netscape", cookies.contains(".youtube.com\tTRUE")
                && cookies.contains("SID\tabc"), cookies.replace("\n", "|"));
    }

    static void testConvertShrink() {
        Ffmpeg.MediaInfo video = Ffmpeg.MediaInfo.byName("/w/movie.mkv", 700_000_000);
        video.duration = 3600; video.height = 1080;
        video.videoCodec = "hevc"; video.audioCodec = "aac";
        List<Ffmpeg.Target> targets = Ffmpeg.targetsFor(video);
        check("convert targets video", targets.contains(Ffmpeg.Target.MP4)
                && targets.contains(Ffmpeg.Target.MP3)
                && !targets.contains(Ffmpeg.Target.JPG), targets.toString());
        String conv = String.join(" ", Ffmpeg.convertArgs(video,
                Ffmpeg.Target.MP4, false, "/w/movie.mp4"));
        check("convert hevc->mp4 x264", conv.contains("libx264")
                && conv.contains("+faststart"), conv);
        video.videoCodec = "h264"; video.pixFmt = "yuv420p";
        String copy = String.join(" ", Ffmpeg.convertArgs(video,
                Ffmpeg.Target.MP4, false, "/w/movie.mp4"));
        check("convert h264 copy", copy.contains("-c copy"), copy);
        Ffmpeg.ShrinkPlan plan = Ffmpeg.shrinkPlan(video, 25L * 1024 * 1024);
        // 25MiB/3600s = 58kbps total -> too small for video.
        check("shrink too small verdict", !plan.possible
                && plan.verdict.equals("tooSmall"), plan.verdict);
        video.duration = 120;
        plan = Ffmpeg.shrinkPlan(video, 25L * 1024 * 1024);
        check("shrink plan bitrates", plan.possible && plan.videoKbps > 1000
                && plan.audioKbps >= 96 && plan.maxHeight <= 1080,
                plan.videoKbps + "+" + plan.audioKbps + " @" + plan.maxHeight);
        double totalKbps = 25.0 * 1024 * 1024 * 8 / 120 / 1000 * 0.95;
        check("shrink math", Math.abs(plan.videoKbps + plan.audioKbps
                - totalKbps) < 2, (plan.videoKbps + plan.audioKbps)
                + " vs " + totalKbps);
        String pass1 = String.join(" ", Ffmpeg.shrinkArgs(video, plan, 1,
                "/w/passlog", "/w/pass1.mp4"));
        String pass2 = String.join(" ", Ffmpeg.shrinkArgs(video, plan, 2,
                "/w/passlog", "/w/out.mp4"));
        check("shrink two-pass", pass1.contains("-pass 1") && pass1.contains("-an")
                && pass2.contains("-pass 2") && pass2.contains("-b:a"), pass2);
        Ffmpeg.MediaInfo audio = Ffmpeg.MediaInfo.byName("/w/song.flac", 30_000_000);
        audio.duration = 240;
        Ffmpeg.ShrinkPlan aplan = Ffmpeg.shrinkPlan(audio, 5L * 1024 * 1024);
        check("shrink audio cap", aplan.possible && aplan.audioKbps <= 320,
                "" + aplan.audioKbps);
        check("already small", Ffmpeg.shrinkPlan(audio, 40_000_000)
                .verdict.equals("alreadySmall"), "");
        String probeJson = "{\"format\":{\"duration\":\"596.5\"},\"streams\":["
                + "{\"codec_type\":\"video\",\"codec_name\":\"h264\","
                + "\"width\":1920,\"height\":1080,\"pix_fmt\":\"yuv420p\"},"
                + "{\"codec_type\":\"audio\",\"codec_name\":\"aac\"}]}";
        Ffmpeg.MediaInfo probed = Ffmpeg.parseProbe("/w/x.mp4", 1000, probeJson);
        check("ffprobe parse", probed.duration == 596.5
                && probed.videoCodec.equals("h264") && probed.hasAudio
                && probed.height == 1080, probed.kind);
    }

    static void testArchive() throws Exception {
        check("detect zip", Archive.detect("photos.zip").format
                == Archive.Format.ZIP, "");
        check("detect tar.gz stem", Archive.detect("backup.tar.gz").stem
                .equals("backup"), "");
        check("detect rar unsupported", !Archive.detect("movie.rar").supported(),
                "");
        check("detect 7z unsupported", !Archive.detect("a.7z").supported(), "");
        check("safe path slip", Archive.safeEntryPath("../evil.txt") == null
                && Archive.safeEntryPath("/abs/ok.txt").equals("abs/ok.txt"), "");

        Path dir = Files.createTempDirectory("prism-phase4");
        Path src = dir.resolve("src");
        Files.createDirectories(src.resolve("sub"));
        Files.write(src.resolve("hello.txt"),
                "hello prism".getBytes(StandardCharsets.UTF_8));
        Files.write(src.resolve("sub/data.bin"), new byte[]{1, 2, 3, 4});
        Path zipFile = dir.resolve("out.zip");
        List<Archive.PackEntry> entries = Archive.packEntries(
                Arrays.asList(src.toFile()));
        try (OutputStream out = Files.newOutputStream(zipFile)) {
            Archive.Result r = Archive.packZip(entries, out, null);
            check("zip pack files", r.files == 2, "" + r.files);
        }
        Path extracted = dir.resolve("extracted");
        Files.createDirectories(extracted);
        try (InputStream in = Files.newInputStream(zipFile)) {
            Archive.Result r = Archive.extractZip(in, Files.size(zipFile),
                    extracted.toFile(), null);
            check("zip extract files", r.files == 2, "" + r.files);
        }
        String hello = new String(Files.readAllBytes(
                extracted.resolve("src/hello.txt")), StandardCharsets.UTF_8);
        check("zip round-trip content", hello.equals("hello prism"), hello);

        // tar.gz fixture built by hand (ustar header).
        byte[] tar = tarEntry("folder/note.txt",
                "tar hello".getBytes(StandardCharsets.UTF_8));
        ByteArrayOutputStream gz = new ByteArrayOutputStream();
        try (java.util.zip.GZIPOutputStream g =
                     new java.util.zip.GZIPOutputStream(gz)) {
            g.write(tar);
            g.write(new byte[1024]);
        }
        Path tarOut = dir.resolve("tar-out");
        Files.createDirectories(tarOut);
        Archive.Result tr = Archive.extractTar(
                new ByteArrayInputStream(gz.toByteArray()), true,
                gz.size(), tarOut.toFile(), null);
        String note = new String(Files.readAllBytes(
                tarOut.resolve("folder/note.txt")), StandardCharsets.UTF_8);
        check("tar.gz extract", tr.files == 1 && note.equals("tar hello"), note);

        // Zip-slip entry is skipped.
        ByteArrayOutputStream evil = new ByteArrayOutputStream();
        try (ZipOutputStream z = new ZipOutputStream(evil)) {
            z.putNextEntry(new ZipEntry("../evil.txt"));
            z.write(1);
            z.closeEntry();
            z.putNextEntry(new ZipEntry("good.txt"));
            z.write(2);
            z.closeEntry();
        }
        Path evilOut = dir.resolve("evil-out");
        Files.createDirectories(evilOut);
        Archive.Result er = Archive.extractZip(
                new ByteArrayInputStream(evil.toByteArray()), evil.size(),
                evilOut.toFile(), null);
        check("zip-slip skipped", er.files == 1 && er.skipped == 1
                && !Files.exists(dir.resolve("evil.txt")),
                er.files + "/" + er.skipped);
    }

    static byte[] tarEntry(String name, byte[] data) {
        byte[] header = new byte[512];
        byte[] nameBytes = name.getBytes(StandardCharsets.UTF_8);
        System.arraycopy(nameBytes, 0, header, 0, nameBytes.length);
        String size = String.format(Locale.ROOT, "%011o", data.length);
        System.arraycopy(size.getBytes(StandardCharsets.UTF_8), 0, header, 124, 11);
        header[156] = '0';
        System.arraycopy("ustar".getBytes(StandardCharsets.UTF_8), 0, header, 257, 5);
        // checksum
        for (int i = 148; i < 156; i++) header[i] = ' ';
        int sum = 0;
        for (byte b : header) sum += b & 0xff;
        String chk = String.format(Locale.ROOT, "%06o", sum);
        System.arraycopy(chk.getBytes(StandardCharsets.UTF_8), 0, header, 148, 6);
        header[154] = 0; header[155] = ' ';
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(header, 0, 512);
        out.write(data, 0, data.length);
        int pad = (512 - (data.length % 512)) % 512;
        out.write(new byte[pad], 0, pad);
        return out.toByteArray();
    }

    static void testTemplateAndSubs() {
        Video.Info info = Video.parse(YT_JSON);
        String name = Video.renderTemplate("%(title)s [%(id)s].%(ext)s",
                info, "mp4", 0, "");
        check("template default", name.equals("Big Buck Bunny [aqz-KE-bpKQ].mp4"),
                name);
        String numbered = Video.renderTemplate(
                "%(playlist_index)03d - %(title).4s.%(ext)s", info, "mp3", 7, "");
        check("template index+cut", numbered.equals("007 - Big .mp3"), numbered);
        check("sanitize windows chars",
                Video.sanitize("a:b?c/d").equals("a：b？c⧸d"),
                Video.sanitize("a:b?c/d"));
        List<Video.Subtitle> fa = Video.pickSubtitles(info, "fa", false);
        check("subtitle pick fa", fa.size() == 1 && fa.get(0).lang.equals("fa"),
                "" + fa.size());
        List<Video.Subtitle> en = Video.pickSubtitles(info, "en.*", false);
        check("subtitle manual over auto", en.size() == 1 && !en.get(0).auto,
                "" + en.size());
        List<Video.Subtitle> enAuto = Video.pickSubtitles(info, "en.*", true);
        check("subtitle auto dedup", enAuto.size() == 1 && !enAuto.get(0).auto,
                "" + enAuto.size());
    }
}
