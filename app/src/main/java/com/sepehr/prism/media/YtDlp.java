package com.sepehr.prism.media;

import com.sepehr.prism.core.Json;
import com.sepehr.prism.core.ProxySpec;
import java.util.*;

/**
 * yt-dlp command construction mirroring upstream probe.rs + plan.rs.
 * Pure functions; the Android runner prepends the bundled python + yt-dlp
 * script path. Progress uses upstream's PRISM/PRISMPP/PRISMFILE templates.
 */
public final class YtDlp {
    private YtDlp() {}

    public static final class Context {
        public String cookies = "";       // Cookie header value
        public String referer = "";
        public String userAgent = "";
        public Map<String, String> headers = new LinkedHashMap<>();
        public ProxySpec proxy;           // may be null
        public String ffmpegDir = "";     // dir containing libffmpeg.so
        public String jsRuntimePath = ""; // libqjs.so path
        public String cookieFile = "";    // Netscape cookies.txt path
    }

    /** Common flags: config isolation, ffmpeg/js locations, proxy, cookies. */
    public static List<String> commonArgs(Context ctx, String pageUrl) {
        List<String> a = new ArrayList<>();
        a.add("--ignore-config");
        a.add("--no-warnings");
        if (ctx != null) {
            if (!ctx.ffmpegDir.isEmpty())
                a.addAll(Arrays.asList("--ffmpeg-location", ctx.ffmpegDir));
            if (!ctx.jsRuntimePath.isEmpty())
                a.addAll(Arrays.asList("--js-runtimes", "quickjs:" + ctx.jsRuntimePath));
            String proxy = proxyArg(ctx.proxy);
            if (proxy != null) a.addAll(Arrays.asList("--proxy", proxy));
            if (!ctx.cookieFile.isEmpty())
                a.addAll(Arrays.asList("--cookies", ctx.cookieFile));
            if (!ctx.referer.isEmpty())
                a.addAll(Arrays.asList("--add-headers", "Referer:" + ctx.referer));
            // Upstream: never force a browser UA on YouTube (per-client UAs).
            if (!ctx.userAgent.isEmpty() && !isYouTube(pageUrl))
                a.addAll(Arrays.asList("--add-headers", "User-Agent:" + ctx.userAgent));
            for (Map.Entry<String, String> h : ctx.headers.entrySet())
                a.addAll(Arrays.asList("--add-headers", h.getKey() + ":" + h.getValue()));
        }
        return a;
    }

    public static boolean isYouTube(String url) {
        if (url == null) return false;
        String u = url.toLowerCase(Locale.ROOT);
        return u.contains("youtube.com") || u.contains("youtu.be")
                || u.contains("youtube-nocookie.com");
    }

    /** ProxySpec -> yt-dlp --proxy value; null = no flag (system/none). */
    public static String proxyArg(ProxySpec spec) {
        if (spec == null) return null;
        String mode = spec.mode == null ? "" : spec.mode.toLowerCase(Locale.ROOT);
        if (mode.isEmpty() || mode.equals("system") || mode.equals("none")) return null;
        if (spec.host == null || spec.host.isEmpty() || spec.port <= 0) return null;
        String scheme = mode.equals("socks5") ? "socks5" : "http";
        StringBuilder b = new StringBuilder(scheme).append("://");
        if (spec.username != null && !spec.username.isEmpty()) {
            b.append(urlEncode(spec.username));
            if (spec.password != null && !spec.password.isEmpty())
                b.append(':').append(urlEncode(spec.password));
            b.append('@');
        }
        b.append(spec.host).append(':').append(spec.port);
        return b.toString();
    }

    private static String urlEncode(String s) {
        try {
            return java.net.URLEncoder.encode(s, "UTF-8")
                    .replace("+", "%20");
        } catch (Exception e) { return s; }
    }

    /** Probe: -J --flat-playlist, playlist only when asked (upstream). */
    public static List<String> probeArgs(Context ctx, String url, boolean wantPlaylist) {
        List<String> a = commonArgs(ctx, url);
        a.addAll(Arrays.asList("-J", "--flat-playlist",
                wantPlaylist ? "--yes-playlist" : "--no-playlist",
                "--", url));
        return a;
    }

    public static final class Options {
        public String container = "mp4";
        public String audioFormat = "m4a";
        public int mp3BitrateKbps = 320;
        public boolean embedSubtitles, writeSubtitles, autoSubtitles;
        public String subLangs = "en.*", subtitleFormat = "srt";
        public boolean embedThumbnail = true, writeThumbnail;
        public boolean embedMetadata = true, embedChapters = true;
        public String sponsorblock = "off"; // off|mark|remove
        public List<String> sponsorCategories =
                new ArrayList<>(SponsorBlock.DEFAULT_CATEGORIES);
        public String fileTemplate = "%(title)s [%(id)s].%(ext)s";
        public String outputDir = "";
        public double sectionStart = -1, sectionEnd = -1; // part of video
    }

    /** Download args for a chosen quality (upstream plan.rs yt-dlp job). */
    public static List<String> downloadArgs(Context ctx, String url,
                                            Video.Choice choice, Options opts) {
        List<String> a = commonArgs(ctx, url);
        boolean whole = opts.sectionStart < 0;
        if (choice.kind.equals("audio")) {
            String fmt = !choice.audioFormatId.isEmpty()
                    ? choice.audioFormatId + "/ba/b" : "ba/b";
            a.addAll(Arrays.asList("-f", fmt, "-x",
                    "--audio-format", choice.audioFormat));
            if (choice.audioFormat.equals("mp3"))
                a.addAll(Arrays.asList("--audio-quality",
                        (choice.audioBitrateKbps > 0
                                ? choice.audioBitrateKbps : opts.mp3BitrateKbps) + "K"));
        } else {
            String fmt;
            if (!choice.formatId.isEmpty()) fmt = choice.formatId;
            else if (!choice.videoFormatId.isEmpty() && !choice.audioFormatId.isEmpty())
                fmt = choice.videoFormatId + "+" + choice.audioFormatId;
            else if (!choice.videoFormatId.isEmpty()) fmt = choice.videoFormatId;
            else fmt = "bv*[height<=" + Math.max(1, choice.height) + "]+ba/b";
            String fallback = choice.height > 0
                    ? "/bv*[height<=" + choice.height + "]+ba/b[height<="
                            + choice.height + "]/b" : "/bv*+ba/b";
            a.addAll(Arrays.asList("-f", fmt + fallback,
                    "--merge-output-format", opts.container,
                    "--remux-video", opts.container));
        }
        a.addAll(Arrays.asList("-N", "8"));
        if (!whole) {
            a.addAll(Arrays.asList("--download-sections",
                    "*" + Ffmpeg.fmtTime(opts.sectionStart) + "-"
                            + (opts.sectionEnd > opts.sectionStart
                                    ? Ffmpeg.fmtTime(opts.sectionEnd) : "inf"),
                    "--downloader-args", "ffmpeg:-progress pipe:1 -nostats"));
        }
        if (whole && (opts.embedSubtitles || opts.writeSubtitles)) {
            a.addAll(Arrays.asList("--sub-langs", opts.subLangs));
            if (opts.writeSubtitles) a.add("--write-subs");
            if (opts.autoSubtitles) a.add("--write-auto-subs");
            if (opts.embedSubtitles) a.add("--embed-subs");
            if (opts.subtitleFormat.equals("srt"))
                a.addAll(Arrays.asList("--convert-subs", "srt"));
        }
        if (whole && opts.embedThumbnail && !choice.kind.equals("audio"))
            a.addAll(Arrays.asList("--embed-thumbnail", "--convert-thumbnails", "jpg"));
        if (whole && opts.embedThumbnail && choice.kind.equals("audio")
                && !choice.audioFormat.equals("opus"))
            a.addAll(Arrays.asList("--embed-thumbnail", "--convert-thumbnails", "jpg"));
        if (opts.writeThumbnail) a.add("--write-thumbnail");
        if (opts.embedMetadata) a.add("--embed-metadata");
        if (whole && opts.embedChapters && !choice.kind.equals("audio"))
            a.add("--embed-chapters");
        if (whole && !opts.sponsorblock.equals("off")) {
            String cats = opts.sponsorCategories.isEmpty()
                    ? "sponsor" : String.join(",", opts.sponsorCategories);
            a.addAll(Arrays.asList(opts.sponsorblock.equals("remove")
                    ? "--sponsorblock-remove" : "--sponsorblock-mark", cats));
        }
        a.addAll(Arrays.asList("--newline", "--progress", "--color", "never",
                "--progress-delta", "0.5",
                "--progress-template", "download:PRISM %(progress)j",
                "--progress-template", "postprocess:PRISMPP %(progress)j",
                "--print", "after_move:PRISMFILE %(filepath)s",
                "--no-mtime", "--windows-filenames", "--no-playlist"));
        if (!opts.outputDir.isEmpty())
            a.addAll(Arrays.asList("-P", opts.outputDir));
        a.addAll(Arrays.asList("-o", opts.fileTemplate, "--", url));
        return a;
    }

    /** Netscape cookies.txt content for a Cookie header scoped to the host. */
    public static String cookieFileContent(String pageUrl, String cookieHeader) {
        String host = hostOf(pageUrl);
        if (host.startsWith("www.")) host = host.substring(4);
        StringBuilder b = new StringBuilder("# Netscape HTTP Cookie File\n");
        if (cookieHeader == null || host.isEmpty()) return b.toString();
        for (String pair : cookieHeader.split(";")) {
            int eq = pair.indexOf('=');
            if (eq <= 0) continue;
            String name = pair.substring(0, eq).trim();
            String value = pair.substring(eq + 1).trim();
            if (name.isEmpty()) continue;
            b.append('.').append(host).append("\tTRUE\t/\tTRUE\t2147483647\t")
                    .append(name).append('\t').append(value).append('\n');
        }
        return b.toString();
    }

    public static String hostOf(String url) {
        try {
            String host = new java.net.URI(url).getHost();
            return host == null ? "" : host.toLowerCase(Locale.ROOT);
        } catch (Exception e) { return ""; }
    }

    // ------------------------------------------------------------- progress
    public static final class Progress {
        public String stage = "downloading"; // downloading|postProcessing|finished
        public long downloaded, total = -1;
        public double speed, eta = -1, percent = -1;
        public String filename = "", status = "";
    }

    /** Parse one PRISM/PRISMPP/PRISMFILE line; null when not ours. */
    public static Progress parseProgressLine(String line) {
        if (line == null) return null;
        line = line.trim();
        if (line.startsWith("PRISMFILE ")) {
            Progress p = new Progress();
            p.stage = "finished";
            p.filename = line.substring(10).trim();
            p.percent = 100;
            return p;
        }
        boolean pp = line.startsWith("PRISMPP ");
        if (!pp && !line.startsWith("PRISM ")) return null;
        String json = line.substring(pp ? 8 : 6).trim();
        try {
            Map<String, Object> m = Json.parseObject(json);
            Progress p = new Progress();
            p.stage = pp ? "postProcessing" : "downloading";
            p.downloaded = (long) num(m, "downloaded_bytes");
            double total = num(m, "total_bytes");
            if (total <= 0) total = num(m, "total_bytes_estimate");
            p.total = total > 0 ? (long) total : -1;
            p.speed = num(m, "speed");
            p.eta = num(m, "eta");
            p.filename = Json.str(m, "filename", "");
            p.status = Json.str(m, "status", "");
            if (p.total > 0) p.percent = p.downloaded * 100.0 / p.total;
            if (pp) {
                String ppName = Json.str(m, "postprocessor", "");
                if (!ppName.isEmpty()) p.status = ppName;
            }
            return p;
        } catch (Exception e) { return null; }
    }

    private static double num(Map<String, Object> m, String k) {
        Object v = m.get(k);
        return v instanceof Number ? ((Number) v).doubleValue() : 0;
    }
}
