package com.sepehr.prism.media;

import java.util.*;

/**
 * ffmpeg argument construction mirroring upstream crates/prism-video
 * ffmpeg.rs + media/{convert,shrink}.rs. Pure functions returning argv
 * lists (without the ffmpeg binary itself), so command construction is
 * unit-tested even though the arm64 binary cannot run in this VM.
 */
public final class Ffmpeg {
    private Ffmpeg() {}

    public static List<String> base() {
        return new ArrayList<>(Arrays.asList(
                "-hide_banner", "-nostdin", "-y",
                "-progress", "pipe:1", "-nostats"));
    }

    // ------------------------------------------------------------- metadata
    /** FFMETADATA1 document with title/artist/date/comment + chapters. */
    public static String ffmetadata(String title, String artist, String date,
                                    String comment, String description,
                                    List<Video.Chapter> chapters) {
        StringBuilder b = new StringBuilder(";FFMETADATA1\n");
        meta(b, "title", title);
        meta(b, "artist", artist);
        meta(b, "date", date);
        meta(b, "comment", comment);
        if (description != null && !description.isEmpty())
            meta(b, "description", description.length() > 2000
                    ? description.substring(0, 2000) : description);
        if (chapters != null) for (Video.Chapter c : chapters) {
            b.append("\n[CHAPTER]\nTIMEBASE=1/1000\n");
            b.append("START=").append(Math.round(c.start * 1000)).append('\n');
            b.append("END=").append(Math.round(c.end * 1000)).append('\n');
            meta(b, "title", c.title == null ? "" : c.title);
        }
        return b.toString();
    }

    private static void meta(StringBuilder b, String key, String value) {
        if (value == null || value.isEmpty()) return;
        b.append(key).append('=');
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c == '=' || c == ';' || c == '#' || c == '\\' || c == '\n')
                b.append('\\');
            b.append(c == '\n' ? 'n' : c);
        }
        b.append('\n');
    }

    /** ISO 639-2 language tag for subtitle streams (common subset). */
    public static String iso6392(String lang) {
        String l = lang == null ? "" : lang.toLowerCase(Locale.ROOT);
        int dash = l.indexOf('-');
        if (dash > 0) l = l.substring(0, dash);
        switch (l) {
            case "en": return "eng"; case "fa": return "fas";
            case "ar": return "ara"; case "de": return "deu";
            case "fr": return "fra"; case "es": return "spa";
            case "ru": return "rus"; case "tr": return "tur";
            case "it": return "ita"; case "pt": return "por";
            case "ja": return "jpn"; case "ko": return "kor";
            case "zh": return "zho"; case "hi": return "hin";
            case "nl": return "nld"; case "pl": return "pol";
            case "uk": return "ukr"; case "id": return "ind";
            case "vi": return "vie"; case "bn": return "ben";
            case "cs": return "ces"; case "el": return "ell";
            case "hy": return "hye"; case "ur": return "urd";
            default: return l.length() == 3 ? l : "und";
        }
    }

    // ------------------------------------------------------------------ mux
    public static final class MuxSpec {
        public String videoPath;                 // required
        public String audioPath;                 // may be null
        public List<String> subtitlePaths = new ArrayList<>();
        public List<String> subtitleLangs = new ArrayList<>();
        public String thumbnailPath;             // jpg, may be null
        public String metadataPath;              // ffmetadata file, may be null
        public String container = "mp4";         // mp4|mkv|webm
        public String outputPath;
        public boolean audioOnly;
    }

    /** Merge video+audio (+subtitles/thumbnail/metadata) with stream copy. */
    public static List<String> muxArgs(MuxSpec spec) {
        List<String> a = base();
        a.addAll(Arrays.asList("-i", spec.videoPath));
        int audioIdx = -1, thumbIdx = -1, metaIdx = -1;
        int next = 1;
        if (spec.audioPath != null) { a.addAll(Arrays.asList("-i", spec.audioPath)); audioIdx = next++; }
        List<Integer> subIdx = new ArrayList<>();
        for (String s : spec.subtitlePaths) {
            a.addAll(Arrays.asList("-i", s)); subIdx.add(next++);
        }
        if (spec.thumbnailPath != null && !spec.container.equals("webm")
                && !spec.container.equals("mkv")) {
            a.addAll(Arrays.asList("-i", spec.thumbnailPath)); thumbIdx = next++;
        }
        if (spec.metadataPath != null) {
            a.addAll(Arrays.asList("-i", spec.metadataPath)); metaIdx = next++;
        }
        if (spec.audioOnly) {
            a.addAll(Arrays.asList("-map", (audioIdx >= 0 ? audioIdx : 0) + ":a:0"));
        } else {
            a.addAll(Arrays.asList("-map", "0:v:0"));
            a.addAll(Arrays.asList("-map", (audioIdx >= 0 ? audioIdx : 0) + ":a:0?"));
        }
        for (int idx : subIdx) a.addAll(Arrays.asList("-map", idx + ":0"));
        if (thumbIdx >= 0) a.addAll(Arrays.asList("-map", thumbIdx + ":0"));
        a.addAll(Arrays.asList("-c", "copy"));
        if (!subIdx.isEmpty()) {
            String subCodec = spec.container.equals("mp4") ? "mov_text"
                    : spec.container.equals("webm") ? "webvtt" : "copy";
            a.addAll(Arrays.asList("-c:s", subCodec));
            for (int i = 0; i < subIdx.size(); i++) {
                String lang = i < spec.subtitleLangs.size()
                        ? spec.subtitleLangs.get(i) : "und";
                a.addAll(Arrays.asList("-metadata:s:s:" + i,
                        "language=" + iso6392(lang)));
                a.addAll(Arrays.asList("-metadata:s:s:" + i, "title=" + lang));
            }
        }
        if (thumbIdx >= 0)
            a.addAll(Arrays.asList("-disposition:v:1", "attached_pic"));
        if (spec.thumbnailPath != null && spec.container.equals("mkv"))
            a.addAll(Arrays.asList("-attach", spec.thumbnailPath,
                    "-metadata:s:t:0", "mimetype=image/jpeg"));
        if (metaIdx >= 0)
            a.addAll(Arrays.asList("-map_metadata", String.valueOf(metaIdx),
                    "-map_chapters", String.valueOf(metaIdx)));
        if (spec.container.equals("mp4"))
            a.addAll(Arrays.asList("-movflags", "+faststart"));
        a.add(spec.outputPath);
        return a;
    }

    /** Remux any container to MP4 by stream copy (upstream remux_to_mp4). */
    public static List<String> remuxMp4Args(String input, String output) {
        List<String> a = base();
        a.addAll(Arrays.asList("-i", input, "-map", "0", "-c", "copy",
                "-movflags", "+faststart", output));
        return a;
    }

    // ------------------------------------------------------- audio extract
    /**
     * Audio conversion like upstream ffmpeg.rs audio table:
     * MP3 libmp3lame (320k or -q:a 0) + ID3v2.3, M4A copy-if-AAC else
     * aac 256k, Opus copy-if-Opus else libopus, FLAC, WAV pcm_s16le.
     * Cover art for mp3/m4a/flac when a thumbnail file is given.
     */
    public static List<String> audioArgs(String input, String sourceCodec,
                                         String format, int mp3Kbps,
                                         String thumbnailPath, String metadataPath,
                                         String output) {
        List<String> a = base();
        a.addAll(Arrays.asList("-i", input));
        int thumbIdx = -1, metaIdx = -1, next = 1;
        boolean cover = thumbnailPath != null
                && (format.equals("mp3") || format.equals("m4a") || format.equals("flac"));
        if (cover) { a.addAll(Arrays.asList("-i", thumbnailPath)); thumbIdx = next++; }
        if (metadataPath != null) {
            a.addAll(Arrays.asList("-i", metadataPath)); metaIdx = next++;
        }
        a.addAll(Arrays.asList("-map", "0:a:0"));
        if (cover) a.addAll(Arrays.asList("-map", thumbIdx + ":0",
                "-c:v", "copy", "-disposition:v:0", "attached_pic"));
        else a.add("-vn");
        a.addAll(Arrays.asList("-sn", "-dn"));
        String src = sourceCodec == null ? "" : sourceCodec.toLowerCase(Locale.ROOT);
        switch (format) {
            case "mp3":
                if (mp3Kbps > 0) a.addAll(Arrays.asList(
                        "-c:a", "libmp3lame", "-b:a", mp3Kbps + "k"));
                else a.addAll(Arrays.asList("-c:a", "libmp3lame", "-q:a", "0"));
                a.addAll(Arrays.asList("-id3v2_version", "3", "-f", "mp3"));
                break;
            case "m4a":
                if (src.startsWith("mp4a") || src.contains("aac"))
                    a.addAll(Arrays.asList("-c:a", "copy"));
                else a.addAll(Arrays.asList("-c:a", "aac", "-b:a", "256k"));
                break;
            case "opus":
                if (src.contains("opus")) a.addAll(Arrays.asList("-c:a", "copy"));
                else a.addAll(Arrays.asList("-c:a", "libopus", "-b:a", "160k"));
                break;
            case "flac": a.addAll(Arrays.asList("-c:a", "flac")); break;
            case "wav": a.addAll(Arrays.asList("-c:a", "pcm_s16le")); break;
            case "ogg": a.addAll(Arrays.asList("-c:a", "libvorbis", "-q:a", "5")); break;
            default: a.addAll(Arrays.asList("-c:a", "copy")); break;
        }
        if (metaIdx >= 0) a.addAll(Arrays.asList("-map_metadata", String.valueOf(metaIdx)));
        a.add(output);
        return a;
    }

    // ------------------------------------------------------------ trim/cut
    /** Trim (upstream "Only a part"): stream copy, keyframe-accurate start. */
    public static List<String> trimArgs(String input, double startSec,
                                        double endSec, String output) {
        List<String> a = base();
        a.addAll(Arrays.asList("-ss", fmtTime(startSec), "-i", input));
        if (endSec > startSec)
            a.addAll(Arrays.asList("-t", fmtTime(endSec - startSec)));
        a.addAll(Arrays.asList("-map", "0", "-c", "copy",
                "-avoid_negative_ts", "make_zero", output));
        return a;
    }

    /**
     * SponsorBlock remove on an already-downloaded file: keep ranges joined
     * with the concat filter (re-encode, exact cuts). Used when the
     * accelerated path downloaded whole streams and mode=remove; the
     * yt-dlp path lets yt-dlp do it itself.
     */
    public static List<String> cutRangesArgs(String input, List<double[]> keep,
                                             String output) {
        List<String> a = base();
        a.addAll(Arrays.asList("-i", input));
        StringBuilder filter = new StringBuilder();
        for (int i = 0; i < keep.size(); i++) {
            double s = keep.get(i)[0], e = keep.get(i)[1];
            filter.append("[0:v]trim=start=").append(fmtTime(s));
            if (e > s) filter.append(":end=").append(fmtTime(e));
            filter.append(",setpts=PTS-STARTPTS[v").append(i).append("];");
            filter.append("[0:a]atrim=start=").append(fmtTime(s));
            if (e > s) filter.append(":end=").append(fmtTime(e));
            filter.append(",asetpts=PTS-STARTPTS[a").append(i).append("];");
        }
        for (int i = 0; i < keep.size(); i++)
            filter.append("[v").append(i).append("][a").append(i).append(']');
        filter.append("concat=n=").append(keep.size()).append(":v=1:a=1[v][a]");
        a.addAll(Arrays.asList("-filter_complex", filter.toString(),
                "-map", "[v]", "-map", "[a]",
                "-c:v", "libx264", "-preset", "veryfast", "-crf", "18",
                "-c:a", "aac", "-b:a", "192k", output));
        return a;
    }

    public static String fmtTime(double sec) {
        return String.format(Locale.ROOT, "%.3f", Math.max(0, sec));
    }

    /** Parse one -progress block line; returns out_time seconds or -1. */
    public static double progressSeconds(String line) {
        if (line == null) return -1;
        if (line.startsWith("out_time_us=")) {
            try { return Long.parseLong(line.substring(12).trim()) / 1_000_000.0; }
            catch (Exception e) { return -1; }
        }
        if (line.startsWith("out_time_ms=")) { // ffmpeg quirk: microseconds too
            try { return Long.parseLong(line.substring(12).trim()) / 1_000_000.0; }
            catch (Exception e) { return -1; }
        }
        return -1;
    }

    // ------------------------------------------------------ media convert
    public enum Target { MP3, M4A, WAV, FLAC, OGG, JPG, PNG, WEBP, MP4, WEBM, GIF;
        public String ext() { return name().toLowerCase(Locale.ROOT); }
        public boolean isAudio() { return ordinal() <= OGG.ordinal(); }
        public boolean isImage() { return this == JPG || this == PNG || this == WEBP; }
        public static Target ofExt(String ext) {
            switch (ext == null ? "" : ext.toLowerCase(Locale.ROOT)) {
                case "mp3": return MP3;
                case "m4a": case "m4b": return M4A;
                case "wav": return WAV;
                case "flac": return FLAC;
                case "ogg": case "oga": return OGG;
                case "jpg": case "jpeg": case "jfif": return JPG;
                case "png": return PNG;
                case "webp": return WEBP;
                case "mp4": case "m4v": return MP4;
                case "webm": return WEBM;
                case "gif": return GIF;
                default: return null;
            }
        }
    }

    public static final class MediaInfo {
        public String path = "", ext = "", kind = "other"; // video|audio|image|other
        public long size;
        public double duration;
        public int width, height;
        public String videoCodec = "", audioCodec = "", pixFmt = "";
        public boolean hasAudio, hasCover;
        private static final Set<String> IMAGE_EXTS = new HashSet<>(Arrays.asList(
                "jpg","jpeg","png","webp","gif","bmp","avif","heic","tif","tiff"));
        private static final Set<String> AUDIO_EXTS = new HashSet<>(Arrays.asList(
                "mp3","m4a","wav","flac","ogg","oga","opus","aac","wma","aiff"));
        private static final Set<String> VIDEO_EXTS = new HashSet<>(Arrays.asList(
                "mp4","mkv","webm","mov","avi","ts","m4v","wmv","flv","3gp","mpg","mpeg"));

        public static MediaInfo byName(String path, long size) {
            MediaInfo m = new MediaInfo();
            m.path = path; m.size = size;
            int dot = path.lastIndexOf('.');
            m.ext = dot > 0 ? path.substring(dot + 1).toLowerCase(Locale.ROOT) : "";
            if (IMAGE_EXTS.contains(m.ext)) m.kind = "image";
            else if (AUDIO_EXTS.contains(m.ext)) { m.kind = "audio"; m.hasAudio = true; }
            else if (VIDEO_EXTS.contains(m.ext)) { m.kind = "video"; m.hasAudio = true; }
            return m;
        }
    }

    /** Upstream targets_for(): most useful first, own format left out. */
    public static List<Target> targetsFor(MediaInfo info) {
        List<Target> all;
        switch (info.kind) {
            case "image": all = Arrays.asList(Target.JPG, Target.PNG, Target.WEBP); break;
            case "audio": all = Arrays.asList(Target.MP3, Target.M4A, Target.WAV,
                    Target.FLAC, Target.OGG); break;
            case "video": all = Arrays.asList(Target.MP4, Target.WEBM,
                    Target.GIF, Target.MP3); break;
            default: return new ArrayList<>();
        }
        Target own = Target.ofExt(info.ext);
        List<Target> out = new ArrayList<>();
        for (Target t : all) {
            if (t == own && !(t == Target.MP4 && !"h264".equals(info.videoCodec))) continue;
            if (t == Target.MP3 && info.kind.equals("video") && !info.hasAudio) continue;
            if (t == Target.GIF && info.duration > 60) continue; // GIF_MAX_SECONDS
            out.add(t);
        }
        return out;
    }

    private static boolean copiesInto(Target target, MediaInfo info) {
        String v = info.videoCodec, a = info.audioCodec;
        if (target == Target.MP4)
            return v.equals("h264")
                    && (info.pixFmt.isEmpty() || info.pixFmt.equals("yuv420p")
                            || info.pixFmt.equals("yuvj420p"))
                    && (a.isEmpty() || a.equals("aac") || a.equals("mp3"));
        if (target == Target.WEBM)
            return (v.equals("vp8") || v.equals("vp9") || v.equals("av1"))
                    && (a.isEmpty() || a.equals("opus") || a.equals("vorbis"));
        return false;
    }

    /** Convert arguments (upstream convert.rs, standard/high quality). */
    public static List<String> convertArgs(MediaInfo info, Target target,
                                           boolean high, String output) {
        List<String> a = base();
        a.addAll(Arrays.asList("-i", info.path));
        if (target.isAudio()) {
            a.addAll(Arrays.asList("-map", "0:a:0", "-vn", "-sn", "-dn"));
            switch (target) {
                case MP3:
                    if (info.audioCodec.equals("mp3") && !high)
                        a.addAll(Arrays.asList("-c:a", "copy"));
                    else if (high) a.addAll(Arrays.asList(
                            "-c:a", "libmp3lame", "-b:a", "320k"));
                    else a.addAll(Arrays.asList("-c:a", "libmp3lame", "-q:a", "2"));
                    a.addAll(Arrays.asList("-id3v2_version", "3", "-f", "mp3"));
                    break;
                case M4A:
                    if (info.audioCodec.equals("aac") && !high)
                        a.addAll(Arrays.asList("-c:a", "copy"));
                    else a.addAll(Arrays.asList("-c:a", "aac", "-b:a",
                            high ? "256k" : "192k"));
                    break;
                case WAV: a.addAll(Arrays.asList("-c:a", "pcm_s16le")); break;
                case FLAC: a.addAll(Arrays.asList("-c:a", "flac")); break;
                case OGG: a.addAll(Arrays.asList("-c:a", "libvorbis",
                        "-q:a", high ? "7" : "5")); break;
                default: break;
            }
            a.add(output);
            return a;
        }
        if (target.isImage()) {
            a.addAll(Arrays.asList("-frames:v", "1"));
            switch (target) {
                case JPG: a.addAll(Arrays.asList("-vf",
                        "format=rgba,negate,premultiply=inplace=1,negate",
                        "-q:v", high ? "2" : "4")); break;
                case PNG: a.addAll(Arrays.asList("-c:v", "png")); break;
                case WEBP: a.addAll(Arrays.asList("-c:v", "libwebp",
                        "-quality", high ? "92" : "82")); break;
                default: break;
            }
            a.add(output);
            return a;
        }
        if (target == Target.GIF) {
            a.addAll(Arrays.asList("-vf",
                    "fps=12,scale=w='min(640,iw)':h=-2:flags=lanczos,"
                            + "split[s0][s1];[s0]palettegen[p];[s1][p]paletteuse",
                    "-loop", "0", output));
            return a;
        }
        // MP4 / WebM video
        a.addAll(Arrays.asList("-map", "0:v:0", "-map", "0:a:0?"));
        if (copiesInto(target, info)) {
            a.addAll(Arrays.asList("-c", "copy"));
        } else if (target == Target.MP4) {
            a.addAll(Arrays.asList("-c:v", "libx264", "-preset", "medium",
                    "-crf", high ? "18" : "21", "-pix_fmt", "yuv420p",
                    "-c:a", "aac", "-b:a", high ? "256k" : "192k"));
        } else {
            a.addAll(Arrays.asList("-c:v", "libvpx-vp9", "-crf", high ? "28" : "32",
                    "-b:v", "0", "-c:a", "libopus", "-b:a", "160k"));
        }
        if (target == Target.MP4) a.addAll(Arrays.asList("-movflags", "+faststart"));
        a.add(output);
        return a;
    }

    // ------------------------------------------------------- make smaller
    // Upstream shrink.rs constants.
    public static final double SHRINK_SAFETY = 0.95;
    public static final double MIN_VIDEO_KBPS = 150;
    public static final double MIN_AUDIO_KBPS = 32;
    public static final int MAX_AUDIO_KBPS = 320;

    public static final class ShrinkPlan {
        public boolean possible;
        public String verdict = ""; // ok|alreadySmall|tooSmall|unknownDuration
        public int videoKbps, audioKbps, maxHeight;
        public long targetBytes;
    }

    /** Resolution rung for a video bitrate (upstream rung_for). */
    public static int rungFor(double videoKbps) {
        if (videoKbps >= 6000) return 2160;
        if (videoKbps >= 3500) return 1440;
        if (videoKbps >= 1800) return 1080;
        if (videoKbps >= 900) return 720;
        if (videoKbps >= 450) return 480;
        if (videoKbps >= 220) return 360;
        return 240;
    }

    public static int audioFor(double totalKbps) {
        if (totalKbps >= 2000) return 192;
        if (totalKbps >= 1000) return 160;
        if (totalKbps >= 500) return 128;
        if (totalKbps >= 250) return 96;
        if (totalKbps >= 120) return 64;
        return 48;
    }

    /** Target-size plan: total bitrate from bytes/duration, split a/v. */
    public static ShrinkPlan shrinkPlan(MediaInfo info, long targetBytes) {
        ShrinkPlan p = new ShrinkPlan();
        p.targetBytes = targetBytes;
        if (info.size > 0 && targetBytes >= info.size) {
            p.verdict = "alreadySmall"; return p;
        }
        if (info.duration <= 0) { p.verdict = "unknownDuration"; return p; }
        double totalKbps = targetBytes * 8.0 / info.duration / 1000 * SHRINK_SAFETY;
        if (info.kind.equals("audio")) {
            if (totalKbps < MIN_AUDIO_KBPS) { p.verdict = "tooSmall"; return p; }
            p.audioKbps = (int) Math.min(MAX_AUDIO_KBPS, totalKbps);
            p.possible = true; p.verdict = "ok";
            return p;
        }
        p.audioKbps = info.hasAudio ? audioFor(totalKbps) : 0;
        double videoKbps = totalKbps - p.audioKbps;
        if (videoKbps < MIN_VIDEO_KBPS) { p.verdict = "tooSmall"; return p; }
        p.videoKbps = (int) videoKbps;
        p.maxHeight = rungFor(videoKbps);
        if (info.height > 0) p.maxHeight = Math.min(p.maxHeight,
                info.height % 2 == 0 ? info.height : info.height - 1);
        p.possible = true; p.verdict = "ok";
        return p;
    }

    /** Two-pass shrink encode; pass 1 or 2, passlog prefix path. */
    public static List<String> shrinkArgs(MediaInfo info, ShrinkPlan plan,
                                          int pass, String passlog, String output) {
        List<String> a = base();
        a.addAll(Arrays.asList("-i", info.path));
        if (info.kind.equals("audio")) {
            a.addAll(Arrays.asList("-map", "0:a:0", "-vn",
                    "-c:a", "libmp3lame", "-b:a", plan.audioKbps + "k",
                    "-id3v2_version", "3", "-f", "mp3", output));
            return a;
        }
        a.addAll(Arrays.asList("-map", "0:v:0"));
        if (pass == 2 && info.hasAudio) a.addAll(Arrays.asList("-map", "0:a:0?"));
        a.addAll(Arrays.asList("-vf",
                "scale=w='if(gte(iw,ih),-2,min(" + plan.maxHeight + ",iw))'"
                        + ":h='if(gte(iw,ih),min(" + plan.maxHeight + ",ih),-2)'",
                "-c:v", "libx264", "-preset", "medium",
                "-b:v", plan.videoKbps + "k",
                "-maxrate", plan.videoKbps + "k",
                "-bufsize", (plan.videoKbps * 2) + "k",
                "-pass", String.valueOf(pass), "-passlogfile", passlog,
                "-pix_fmt", "yuv420p"));
        if (pass == 1) {
            a.addAll(Arrays.asList("-an", "-f", "mp4", output));
        } else {
            if (info.hasAudio)
                a.addAll(Arrays.asList("-c:a", "aac", "-b:a", plan.audioKbps + "k"));
            a.addAll(Arrays.asList("-movflags", "+faststart", output));
        }
        return a;
    }

    /** ffprobe JSON parse (duration/streams) for media tools. */
    public static MediaInfo parseProbe(String path, long size, String json) {
        MediaInfo info = MediaInfo.byName(path, size);
        try {
            Map<String, Object> root = com.sepehr.prism.core.Json.parseObject(json);
            Map<String, Object> format = com.sepehr.prism.core.Json.obj(root.get("format"));
            if (format != null) {
                Object d = format.get("duration");
                if (d instanceof Number) info.duration = ((Number) d).doubleValue();
                else if (d instanceof String)
                    info.duration = Double.parseDouble((String) d);
            }
            boolean sawVideo = false, sawAudio = false;
            for (Object s : com.sepehr.prism.core.Json.list(root, "streams")) {
                Map<String, Object> m = com.sepehr.prism.core.Json.obj(s);
                if (m == null) continue;
                String type = com.sepehr.prism.core.Json.str(m, "codec_type", "");
                String codec = com.sepehr.prism.core.Json.str(m, "codec_name", "");
                Map<String, Object> disp =
                        com.sepehr.prism.core.Json.obj(m.get("disposition"));
                boolean attached = disp != null
                        && com.sepehr.prism.core.Json.num(disp, "attached_pic", 0) == 1;
                if (type.equals("video") && attached) info.hasCover = true;
                else if (type.equals("video") && !sawVideo) {
                    sawVideo = true;
                    info.videoCodec = codec;
                    info.pixFmt = com.sepehr.prism.core.Json.str(m, "pix_fmt", "");
                    info.width = (int) com.sepehr.prism.core.Json.num(m, "width", 0);
                    info.height = (int) com.sepehr.prism.core.Json.num(m, "height", 0);
                } else if (type.equals("audio") && !sawAudio) {
                    sawAudio = true;
                    info.audioCodec = codec;
                }
            }
            info.hasAudio = sawAudio;
            if (sawVideo && info.duration > 0) info.kind = "video";
            else if (sawAudio && !sawVideo) info.kind = "audio";
            else if (sawVideo) info.kind = "image";
        } catch (Exception ignored) {}
        return info;
    }

    public static List<String> probeArgs(String path) {
        return Arrays.asList("-hide_banner", "-v", "error",
                "-show_format", "-show_streams", "-of", "json", path);
    }
}
