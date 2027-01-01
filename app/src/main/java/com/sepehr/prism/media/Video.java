package com.sepehr.prism.media;

import com.sepehr.prism.core.Json;
import java.util.*;

/**
 * Video model mirroring upstream crates/prism-video (model.rs + choices.rs):
 * parses yt-dlp {@code -J} JSON (single video or flat playlist), builds the
 * quality-picker choices (one per height/HDR bucket, codec preference per
 * container, paired audio; audio-only MP3/M4A/Opus/FLAC), renders the file
 * name template subset and sanitizes names like yt-dlp --windows-filenames.
 * Pure logic, JVM-testable; no Android imports.
 */
public final class Video {
    private Video() {}

    public static final class Format {
        public String id = "", url = "", ext = "", protocol = "";
        public String vcodec = "", acodec = "", language = "", formatNote = "";
        public int width, height;
        public double fps, tbr, vbr, abr;
        public long filesize = -1, filesizeApprox = -1;
        public boolean hasDrm;
        public Map<String, String> httpHeaders = new LinkedHashMap<>();
        public String cookies = "";
        public String kind() { // video|audio|muxed|other (upstream Format.kind)
            boolean v = !vcodec.isEmpty() && !vcodec.equals("none");
            boolean a = !acodec.isEmpty() && !acodec.equals("none");
            if (v && a) return "muxed";
            if (v) return "video";
            if (a) return "audio";
            return "other";
        }
        public boolean usable() {
            return !hasDrm && !kind().equals("other") && !url.isEmpty()
                    && !ext.equals("mhtml") && !formatNote.toLowerCase(Locale.ROOT).contains("storyboard");
        }
        public boolean fragmented() {
            String p = protocol.toLowerCase(Locale.ROOT);
            return p.contains("m3u8") || p.contains("dash") || p.contains("fragment")
                    || url.contains(".m3u8") || url.contains(".mpd");
        }
        public boolean directHttp() {
            return (protocol.isEmpty() || protocol.equals("https") || protocol.equals("http"))
                    && !fragmented() && url.startsWith("http");
        }
        public long estSize(double durationSec) {
            if (filesize > 0) return filesize;
            if (filesizeApprox > 0) return filesizeApprox;
            double kbps = tbr > 0 ? tbr : vbr + abr;
            if (kbps > 0 && durationSec > 0) return (long) (kbps * 1000 / 8 * durationSec);
            return -1;
        }
        public boolean hdr() {
            String n = formatNote.toLowerCase(Locale.ROOT);
            return n.contains("hdr") || vcodec.contains("vp09.02") || vcodec.contains("av01.0.1");
        }
    }

    public static final class Subtitle {
        public String lang = "", url = "", ext = "", name = "";
        public boolean auto;
    }

    public static final class Chapter {
        public double start, end;
        public String title = "";
        public Chapter() {}
        public Chapter(double s, double e, String t) { start = s; end = e; title = t; }
    }

    public static final class Entry {
        public String id = "", url = "", title = "", uploader = "", thumbnail = "";
        public double duration;
    }

    public static final class Info {
        public String id = "", title = "", uploader = "", channel = "";
        public String webpageUrl = "", extractor = "", thumbnail = "";
        public String description = "", uploadDate = "";
        public double duration;
        public boolean isLive, hasDrm;
        public List<Format> formats = new ArrayList<>();
        public List<Subtitle> subtitles = new ArrayList<>();
        public List<Chapter> chapters = new ArrayList<>();
        public boolean playlist;
        public String playlistTitle = "";
        public List<Entry> entries = new ArrayList<>();
        public Format formatById(String id) {
            for (Format f : formats) if (f.id.equals(id)) return f;
            return null;
        }
    }

    /** One quality-picker entry (upstream Choice). */
    public static final class Choice {
        public String id = "", kind = "video"; // video|audio
        public String label = "", subLabel = "";
        public int height;
        public double fps;
        public boolean hdr;
        public String videoFormatId = "", audioFormatId = "", formatId = "";
        public String container = "mp4", audioFormat = "";
        public int audioBitrateKbps; // mp3 choice
        public long estSize = -1;
        public boolean accelerable;
    }

    // ------------------------------------------------------------ parsing
    private static double numD(Map<String, Object> m, String k) {
        Object v = m.get(k);
        if (v instanceof Number) return ((Number) v).doubleValue();
        if (v instanceof String) try { return Double.parseDouble((String) v); } catch (Exception e) { return 0; }
        return 0;
    }
    private static String str(Map<String, Object> m, String k) {
        Object v = m.get(k);
        return v instanceof String ? (String) v : "";
    }

    public static Info parse(String json) {
        return parse(Json.parseObject(json));
    }

    public static Info parse(Map<String, Object> root) {
        Info info = new Info();
        String type = str(root, "_type");
        List<Object> entries = Json.list(root, "entries");
        if (type.equals("playlist") || (!entries.isEmpty() && Json.list(root, "formats").isEmpty())) {
            info.playlist = true;
            info.playlistTitle = firstNonEmpty(str(root, "title"), str(root, "playlist_title"));
            info.title = info.playlistTitle;
            info.id = str(root, "id");
            info.webpageUrl = str(root, "webpage_url");
            info.extractor = firstNonEmpty(str(root, "extractor_key"), str(root, "extractor"));
            for (Object e : entries) {
                Map<String, Object> m = Json.obj(e);
                if (m == null) continue;
                Entry en = new Entry();
                en.id = str(m, "id");
                en.url = firstNonEmpty(str(m, "url"), str(m, "webpage_url"));
                if (en.url.isEmpty() && !en.id.isEmpty()
                        && info.extractor.toLowerCase(Locale.ROOT).contains("youtube"))
                    en.url = "https://www.youtube.com/watch?v=" + en.id;
                en.title = str(m, "title");
                en.uploader = firstNonEmpty(str(m, "uploader"), str(m, "channel"));
                en.duration = numD(m, "duration");
                en.thumbnail = str(m, "thumbnail");
                if (!en.url.isEmpty()) info.entries.add(en);
            }
            return info;
        }
        info.id = str(root, "id");
        info.title = str(root, "title");
        info.uploader = str(root, "uploader");
        info.channel = str(root, "channel");
        info.webpageUrl = str(root, "webpage_url");
        info.extractor = firstNonEmpty(str(root, "extractor_key"), str(root, "extractor"));
        info.thumbnail = str(root, "thumbnail");
        info.description = str(root, "description");
        info.uploadDate = str(root, "upload_date");
        info.duration = numD(root, "duration");
        info.isLive = Json.bool(root, "is_live", false)
                || "is_live".equals(str(root, "live_status"));
        for (Object f : Json.list(root, "formats")) {
            Map<String, Object> m = Json.obj(f);
            if (m == null) continue;
            Format fmt = new Format();
            fmt.id = str(m, "format_id");
            fmt.url = str(m, "url");
            fmt.ext = str(m, "ext");
            fmt.protocol = str(m, "protocol");
            fmt.vcodec = str(m, "vcodec");
            fmt.acodec = str(m, "acodec");
            fmt.language = str(m, "language");
            fmt.formatNote = str(m, "format_note");
            fmt.width = (int) numD(m, "width");
            fmt.height = (int) numD(m, "height");
            fmt.fps = numD(m, "fps");
            fmt.tbr = numD(m, "tbr"); fmt.vbr = numD(m, "vbr"); fmt.abr = numD(m, "abr");
            fmt.filesize = (long) numD(m, "filesize");
            if (fmt.filesize <= 0) fmt.filesize = -1;
            fmt.filesizeApprox = (long) numD(m, "filesize_approx");
            if (fmt.filesizeApprox <= 0) fmt.filesizeApprox = -1;
            Object drm = m.get("has_drm");
            fmt.hasDrm = Boolean.TRUE.equals(drm); // "maybe" = not DRM (upstream)
            Map<String, Object> headers = Json.obj(m.get("http_headers"));
            if (headers != null) for (Map.Entry<String, Object> h : headers.entrySet())
                if (h.getValue() instanceof String)
                    fmt.httpHeaders.put(h.getKey(), (String) h.getValue());
            fmt.cookies = str(m, "cookies");
            info.formats.add(fmt);
        }
        info.hasDrm = !info.formats.isEmpty();
        for (Format f : info.formats) if (f.usable()) info.hasDrm = false;
        parseSubtitles(info, Json.obj(root.get("subtitles")), false);
        parseSubtitles(info, Json.obj(root.get("automatic_captions")), true);
        for (Object c : Json.list(root, "chapters")) {
            Map<String, Object> m = Json.obj(c);
            if (m == null) continue;
            Chapter ch = new Chapter(numD(m, "start_time"), numD(m, "end_time"), str(m, "title"));
            if (ch.end <= ch.start && info.duration > ch.start) ch.end = info.duration;
            info.chapters.add(ch);
        }
        return info;
    }

    private static void parseSubtitles(Info info, Map<String, Object> byLang, boolean auto) {
        if (byLang == null) return;
        for (Map.Entry<String, Object> e : byLang.entrySet()) {
            if (!(e.getValue() instanceof List)) continue;
            Subtitle best = null;
            for (Object o : (List<?>) e.getValue()) {
                Map<String, Object> m = Json.obj(o);
                if (m == null) continue;
                String ext = str(m, "ext");
                // Accelerated path takes vtt/srt/ass only (upstream limitation).
                int rank = ext.equals("vtt") ? 3 : ext.equals("srt") ? 2 : ext.equals("ass") ? 1 : 0;
                if (rank == 0) continue;
                if (best == null || rank > (best.ext.equals("vtt") ? 3 : best.ext.equals("srt") ? 2 : 1)) {
                    best = new Subtitle();
                    best.lang = e.getKey(); best.url = str(m, "url");
                    best.ext = ext; best.name = str(m, "name"); best.auto = auto;
                }
            }
            if (best != null && !best.url.isEmpty()) info.subtitles.add(best);
        }
    }

    private static String firstNonEmpty(String a, String b) {
        return a != null && !a.isEmpty() ? a : (b == null ? "" : b);
    }

    // ------------------------------------------------------------- choices
    static String codecFamily(String vcodec) {
        String v = vcodec.toLowerCase(Locale.ROOT);
        if (v.startsWith("avc") || v.startsWith("h264")) return "h264";
        if (v.startsWith("av01") || v.startsWith("av1")) return "av1";
        if (v.startsWith("vp9") || v.startsWith("vp09")) return "vp9";
        if (v.startsWith("vp8") || v.startsWith("vp08")) return "vp8";
        if (v.startsWith("hev") || v.startsWith("hvc") || v.startsWith("h265")) return "hevc";
        return v;
    }

    private static int codecRank(String family, String container, boolean hdr,
                                 String preferredCodec) {
        if (preferredCodec != null && !preferredCodec.isEmpty()
                && family.equals(preferredCodec)) return 100;
        String[] order;
        if (container.equals("webm")) order = new String[]{"vp9", "av1", "vp8", "h264", "hevc"};
        else if (container.equals("mkv")) order = new String[]{"vp9", "av1", "h264", "hevc", "vp8"};
        else if (hdr) order = new String[]{"av1", "vp9", "hevc", "h264", "vp8"};
        else order = new String[]{"h264", "av1", "vp9", "hevc", "vp8"};
        for (int i = 0; i < order.length; i++)
            if (order[i].equals(family)) return order.length - i;
        return 0;
    }

    /** Best audio to pair with a video choice (upstream audio pairing order). */
    public static Format bestAudio(Info info, String container) {
        Format best = null;
        for (Format f : info.formats) {
            if (!f.usable() || !f.kind().equals("audio")) continue;
            if (best == null || audioScore(f, container) > audioScore(best, container)) best = f;
        }
        return best;
    }

    private static double audioScore(Format f, String container) {
        double s = f.abr > 0 ? f.abr : f.tbr;
        String a = f.acodec.toLowerCase(Locale.ROOT);
        boolean aac = a.startsWith("mp4a") || a.contains("aac");
        boolean opus = a.contains("opus");
        if (container.equals("mp4") && aac) s += 10000;
        if (!container.equals("mp4") && opus) s += 10000;
        if (f.directHttp()) s += 1000;
        if (f.formatNote.toLowerCase(Locale.ROOT).contains("drc")) s -= 5000;
        if (f.language.endsWith("-orig") || f.formatNote.contains("original")) s += 20000;
        return s;
    }

    /**
     * Quality picker list like upstream choices(): video buckets by
     * (height, HDR) highest first, then audio-only MP3 320 / M4A / Opus /
     * FLAC. Container falls back to MKV when codecs cannot fit (e.g. H.264
     * in WebM).
     */
    public static List<Choice> choices(Info info, String container, String preferredCodec) {
        List<Choice> out = new ArrayList<>();
        if (info.playlist || info.hasDrm) return out;
        if (container == null || container.isEmpty()) container = "mp4";
        // bucket key height*2 + hdr
        Map<Integer, List<Format>> buckets = new TreeMap<>(Collections.reverseOrder());
        for (Format f : info.formats) {
            if (!f.usable()) continue;
            if (f.kind().equals("video") || f.kind().equals("muxed")) {
                int h = f.height > 0 ? f.height : 0;
                int key = h * 2 + (f.hdr() ? 1 : 0);
                buckets.computeIfAbsent(key, k -> new ArrayList<>()).add(f);
            }
        }
        Format audio = bestAudio(info, container);
        for (Map.Entry<Integer, List<Format>> bucket : buckets.entrySet()) {
            List<Format> cands = bucket.getValue();
            final String cont = container;
            cands.sort((a, b) -> {
                int c = Double.compare(b.fps, a.fps);
                if (c != 0) return c;
                c = Integer.compare(codecRank(codecFamily(b.vcodec), cont, b.hdr(), preferredCodec),
                        codecRank(codecFamily(a.vcodec), cont, a.hdr(), preferredCodec));
                if (c != 0) return c;
                c = Boolean.compare(a.kind().equals("muxed"), b.kind().equals("muxed"));
                if (c != 0) return c;
                c = Boolean.compare(b.directHttp(), a.directHttp());
                if (c != 0) return c;
                return Double.compare(b.tbr, a.tbr);
            });
            Format v = cands.get(0);
            Choice ch = new Choice();
            ch.kind = "video";
            ch.height = v.height;
            ch.fps = v.fps;
            ch.hdr = v.hdr();
            String fam = codecFamily(v.vcodec);
            ch.container = container;
            if (container.equals("webm") && (fam.equals("h264") || fam.equals("hevc")))
                ch.container = "mkv";
            if (v.kind().equals("muxed")) {
                ch.formatId = v.id;
                ch.accelerable = v.directHttp();
                ch.estSize = v.estSize(info.duration);
            } else {
                ch.videoFormatId = v.id;
                ch.audioFormatId = audio == null ? "" : audio.id;
                ch.accelerable = v.directHttp() && (audio == null || audio.directHttp());
                long vs = v.estSize(info.duration);
                long as = audio == null ? 0 : audio.estSize(info.duration);
                ch.estSize = vs > 0 && as >= 0 ? vs + Math.max(0, as) : -1;
            }
            ch.id = "v" + ch.height + (ch.hdr ? "hdr" : "");
            ch.label = (ch.height > 0 ? ch.height + "p" : "Video")
                    + (ch.fps > 30 ? String.valueOf((int) Math.round(ch.fps)) : "")
                    + (ch.hdr ? " · HDR" : "")
                    + " · " + fam.toUpperCase(Locale.ROOT).replace("H264", "H.264");
            ch.subLabel = ch.container.toUpperCase(Locale.ROOT)
                    + (ch.estSize > 0 ? " · ~" + humanBytes(ch.estSize) : "");
            out.add(ch);
        }
        // Audio-only choices (upstream: MP3 320 converted, M4A, Opus, FLAC)
        if (audio != null || !buckets.isEmpty()) {
            String[][] audioChoices = {
                    {"mp3", "MP3 · 320 kbps"}, {"m4a", "M4A"}, {"opus", "Opus"}, {"flac", "FLAC"}};
            for (String[] ac : audioChoices) {
                Choice ch = new Choice();
                ch.kind = "audio";
                ch.id = "a-" + ac[0];
                ch.audioFormat = ac[0];
                ch.audioBitrateKbps = ac[0].equals("mp3") ? 320 : 0;
                ch.audioFormatId = audio == null ? "" : audio.id;
                ch.formatId = ch.audioFormatId;
                ch.accelerable = audio != null && audio.directHttp();
                ch.label = ac[1];
                long est = -1;
                if (ac[0].equals("mp3") && info.duration > 0)
                    est = (long) (320_000 / 8 * info.duration);
                else if (audio != null) est = audio.estSize(info.duration);
                ch.estSize = est;
                ch.subLabel = ac[0].toUpperCase(Locale.ROOT)
                        + (est > 0 ? " · ~" + humanBytes(est) : "");
                out.add(ch);
            }
        }
        return out;
    }

    /** Pick the default choice at/under the preferred height (0 = best). */
    public static int defaultChoice(List<Choice> choices, int preferredHeight,
                                    boolean audioOnly, String audioFormat) {
        if (choices.isEmpty()) return -1;
        if (audioOnly) {
            for (int i = 0; i < choices.size(); i++)
                if (choices.get(i).kind.equals("audio")
                        && choices.get(i).audioFormat.equals(
                                audioFormat == null || audioFormat.isEmpty() ? "m4a" : audioFormat))
                    return i;
            for (int i = 0; i < choices.size(); i++)
                if (choices.get(i).kind.equals("audio")) return i;
        }
        int best = -1;
        for (int i = 0; i < choices.size(); i++) {
            Choice c = choices.get(i);
            if (!c.kind.equals("video")) continue;
            if (preferredHeight <= 0) return i;
            if (c.height <= preferredHeight) return i;
            best = i;
        }
        return best >= 0 ? best : 0;
    }

    public static String humanBytes(long n) {
        if (n < 1024) return n + " B";
        String[] u = {"KB", "MB", "GB", "TB"};
        double v = n;
        int i = -1;
        while (v >= 1024 && i < u.length - 1) { v /= 1024; i++; }
        return String.format(Locale.US, v >= 100 ? "%.0f %s" : "%.1f %s", v, u[i]);
    }

    // -------------------------------------------------------- file naming
    /** yt-dlp --windows-filenames replacements (upstream template.rs). */
    public static String sanitize(String name) {
        if (name == null) return "video";
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            switch (c) {
                case ':': b.append('：'); break;
                case '?': b.append('？'); break;
                case '/': b.append('⧸'); break;
                case '\\': b.append('⧹'); break;
                case '*': b.append('＊'); break;
                case '"': b.append('＂'); break;
                case '<': b.append('＜'); break;
                case '>': b.append('＞'); break;
                case '|': b.append('｜'); break;
                default:
                    if (c < 0x20) b.append(' ');
                    else b.append(c);
            }
        }
        String s = b.toString().trim();
        while (s.endsWith(".") || s.endsWith(" ")) s = s.substring(0, s.length() - 1);
        if (s.isEmpty()) s = "video";
        if (s.length() > 180) s = s.substring(0, 180).trim();
        return s;
    }

    /**
     * Template subset (upstream template.rs): %(title)s, %(id)s, %(ext)s,
     * %(uploader)s, %(channel)s, %(upload_date)s, %(playlist_index)03d,
     * %(field|default)s, %(a,b)s fallback, %(title).50s cut, %%.
     * Unknown/missing fields render as empty with their separators kept
     * simple: the caller trims dangling " - " / " []".
     */
    public static String renderTemplate(String template, Info info, String ext,
                                        int playlistIndex, String playlistTitle) {
        if (template == null || template.isEmpty())
            template = "%(title)s [%(id)s].%(ext)s";
        Map<String, String> fields = new HashMap<>();
        fields.put("title", info.title);
        fields.put("id", info.id);
        fields.put("ext", ext);
        fields.put("uploader", info.uploader);
        fields.put("channel", info.channel.isEmpty() ? info.uploader : info.channel);
        fields.put("upload_date", info.uploadDate);
        fields.put("extractor", info.extractor);
        fields.put("playlist_title", playlistTitle == null ? "" : playlistTitle);
        fields.put("playlist_index", playlistIndex > 0 ? String.valueOf(playlistIndex) : "");
        fields.put("duration", info.duration > 0 ? String.valueOf((long) info.duration) : "");
        StringBuilder out = new StringBuilder();
        int i = 0;
        while (i < template.length()) {
            char c = template.charAt(i);
            if (c == '%' && i + 1 < template.length() && template.charAt(i + 1) == '%') {
                out.append('%'); i += 2; continue;
            }
            if (c == '%' && i + 1 < template.length() && template.charAt(i + 1) == '(') {
                int close = template.indexOf(')', i + 2);
                if (close < 0) { out.append(c); i++; continue; }
                String spec = template.substring(i + 2, close);
                int j = close + 1;
                // optional .NN cut / 0NN width then s or d
                StringBuilder fmt = new StringBuilder();
                while (j < template.length()
                        && (Character.isDigit(template.charAt(j)) || template.charAt(j) == '.'))
                    fmt.append(template.charAt(j++));
                char conv = j < template.length() ? template.charAt(j) : 's';
                if (conv == 's' || conv == 'd') j++;
                String value = fieldValue(spec, fields);
                if (conv == 'd' && fmt.length() > 0) {
                    try {
                        int width = Integer.parseInt(fmt.toString());
                        if (width > 0 && width <= 16) {
                            value = String.format(Locale.ROOT, "%0" + width + "d",
                                    Long.parseLong(value.isEmpty() ? "0" : value));
                        }
                    } catch (Exception ignored) {}
                } else if (fmt.toString().startsWith(".")) {
                    try {
                        int cut = Integer.parseInt(fmt.substring(1));
                        if (cut >= 0 && value.length() > cut) value = value.substring(0, cut);
                    } catch (Exception ignored) {}
                }
                out.append(value);
                i = j;
                continue;
            }
            out.append(c);
            i++;
        }
        String name = out.toString();
        name = name.replaceAll("\\s+-\\s+(?=\\.|$)", "");
        name = name.replace(" []", "").replace("()", "");
        return sanitize(name);
    }

    private static String fieldValue(String spec, Map<String, String> fields) {
        String def = null;
        int bar = spec.indexOf('|');
        if (bar >= 0) { def = spec.substring(bar + 1); spec = spec.substring(0, bar); }
        for (String name : spec.split(",")) {
            String v = fields.get(name.trim());
            if (v != null && !v.isEmpty()) return v;
        }
        return def == null ? "" : def;
    }

    /** Subtitles matching a yt-dlp lang pattern list ("en.*,cs,all"). */
    public static List<Subtitle> pickSubtitles(Info info, String langs, boolean auto) {
        List<Subtitle> out = new ArrayList<>();
        if (langs == null || langs.trim().isEmpty()) langs = "en.*";
        for (String pattern : langs.split(",")) {
            String p = pattern.trim();
            if (p.isEmpty()) continue;
            for (Subtitle s : info.subtitles) {
                if (s.auto && !auto) continue;
                boolean match = p.equals("all") || s.lang.equals(p)
                        || (p.endsWith(".*") && (s.lang.equals(p.substring(0, p.length() - 2))
                                || s.lang.startsWith(p.substring(0, p.length() - 1))));
                if (match && !out.contains(s)) out.add(s);
            }
        }
        // Prefer manual over auto for the same language.
        List<Subtitle> dedup = new ArrayList<>();
        for (Subtitle s : out) {
            boolean replaced = false;
            for (int i = 0; i < dedup.size(); i++) {
                if (dedup.get(i).lang.equals(s.lang)) {
                    if (dedup.get(i).auto && !s.auto) dedup.set(i, s);
                    replaced = true;
                }
            }
            if (!replaced) dedup.add(s);
        }
        return dedup;
    }
}
