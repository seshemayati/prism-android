package com.sepehr.prism.media;

import com.sepehr.prism.core.Json;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;

/**
 * SponsorBlock (upstream sponsorblock.rs): privacy-preserving hash-prefix
 * endpoint, segment parsing, chapter overlay for "mark" mode and the keep
 * ranges for "remove" mode. Pure logic.
 */
public final class SponsorBlock {
    private SponsorBlock() {}

    public static final String DEFAULT_API = "https://sponsor.ajay.app";
    /** Upstream default categories (model.rs SponsorBlockOptions). */
    public static final List<String> DEFAULT_CATEGORIES =
            Arrays.asList("sponsor", "selfpromo", "interaction");
    public static final String[] ALL_CATEGORIES = {
            "sponsor", "selfpromo", "interaction", "intro", "outro",
            "preview", "filler", "music_offtopic", "hook"};

    public static final class Segment {
        public double start, end;
        public String category = "sponsor", actionType = "skip";
        public Segment() {}
        public Segment(double s, double e, String c) { start = s; end = e; category = c; }
    }

    public static String categoryName(String cat) {
        switch (cat) {
            case "sponsor": return "Sponsor";
            case "intro": return "Intermission/Intro Animation";
            case "outro": return "Endcards/Credits";
            case "selfpromo": return "Unpaid/Self Promotion";
            case "preview": return "Preview/Recap";
            case "filler": return "Filler Tangent";
            case "interaction": return "Interaction Reminder";
            case "music_offtopic": return "Non-Music Section";
            case "hook": return "Hook/Greetings";
            case "poi_highlight": return "Highlight";
            case "chapter": return "Chapter";
            default: return cat;
        }
    }

    public static String sha256Hex(String text) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(text.getBytes(StandardCharsets.UTF_8));
            StringBuilder b = new StringBuilder();
            for (byte x : digest) b.append(String.format(Locale.ROOT, "%02x", x));
            return b.toString();
        } catch (Exception e) { return ""; }
    }

    public static String requestUrl(String api, String videoId, List<String> categories) {
        String hash = sha256Hex(videoId == null ? "" : videoId);
        String prefix = hash.length() >= 4 ? hash.substring(0, 4) : hash;
        StringBuilder cats = new StringBuilder("[");
        for (int i = 0; i < categories.size(); i++) {
            if (i > 0) cats.append(',');
            cats.append('"').append(categories.get(i)).append('"');
        }
        cats.append(']');
        String base = api == null || api.isEmpty() ? DEFAULT_API : api;
        while (base.endsWith("/")) base = base.substring(0, base.length() - 1);
        return base + "/api/skipSegments/" + prefix
                + "?categories=" + urlEncode(cats.toString())
                + "&actionTypes=" + urlEncode("[\"skip\",\"mute\"]");
    }

    private static String urlEncode(String s) {
        try { return java.net.URLEncoder.encode(s, "UTF-8"); }
        catch (Exception e) { return s; }
    }

    /** Both response shapes: direct list, or hash-prefix grouped by videoID. */
    public static List<Segment> parse(String json, String videoId) {
        List<Segment> out = new ArrayList<>();
        Object v;
        try { v = Json.parse(json); } catch (Exception e) { return out; }
        if (!(v instanceof List)) return out;
        for (Object item : (List<?>) v) {
            Map<String, Object> m = Json.obj(item);
            if (m == null) continue;
            Object segs = m.get("segments");
            if (segs instanceof List) {
                if (!videoId.equals(Json.str(m, "videoID", ""))) continue;
                for (Object s : (List<?>) segs) addSegment(out, Json.obj(s));
            } else {
                addSegment(out, m);
            }
        }
        out.removeIf(s -> s.end <= s.start || s.start < 0);
        out.sort(Comparator.comparingDouble(s -> s.start));
        return out;
    }

    private static void addSegment(List<Segment> out, Map<String, Object> m) {
        if (m == null) return;
        Object seg = m.get("segment");
        if (!(seg instanceof List) || ((List<?>) seg).size() < 2) return;
        Object a = ((List<?>) seg).get(0), b = ((List<?>) seg).get(1);
        if (!(a instanceof Number) || !(b instanceof Number)) return;
        Segment s = new Segment(((Number) a).doubleValue(),
                ((Number) b).doubleValue(), Json.str(m, "category", "sponsor"));
        s.actionType = Json.str(m, "actionType", "skip");
        out.add(s);
    }

    /** Merged, clamped segments (overlaps coalesced) for cutting. */
    public static List<Segment> merged(List<Segment> segments, double duration) {
        List<Segment> sorted = new ArrayList<>(segments);
        sorted.sort(Comparator.comparingDouble(s -> s.start));
        List<Segment> out = new ArrayList<>();
        for (Segment s : sorted) {
            double start = Math.max(0, s.start);
            double end = duration > 0 ? Math.min(duration, s.end) : s.end;
            if (end <= start) continue;
            if (!out.isEmpty() && start <= out.get(out.size() - 1).end) {
                Segment last = out.get(out.size() - 1);
                last.end = Math.max(last.end, end);
            } else {
                out.add(new Segment(start, end, s.category));
            }
        }
        return out;
    }

    /** Ranges to KEEP when removing segments: [start,end] pairs. */
    public static List<double[]> keepRanges(List<Segment> segments, double duration) {
        List<double[]> keep = new ArrayList<>();
        double cursor = 0;
        for (Segment s : merged(segments, duration)) {
            if (s.start > cursor) keep.add(new double[]{cursor, s.start});
            cursor = Math.max(cursor, s.end);
        }
        if (duration > cursor) keep.add(new double[]{cursor, duration});
        else if (duration <= 0 && cursor > 0) keep.add(new double[]{cursor, -1});
        return keep;
    }

    /**
     * Overlay segments onto chapters like yt-dlp --sponsorblock-mark
     * (upstream merge_into_chapters): existing chapters split around
     * segments, segments become "[SponsorBlock]: <Category>", gaps become
     * untitled chapters.
     */
    public static List<Video.Chapter> mergeIntoChapters(
            List<Video.Chapter> chapters, List<Segment> segments, double duration) {
        List<Segment> segs = merged(segments, duration);
        if (segs.isEmpty()) return chapters;
        // Category label per merged segment: keep first segment's category.
        List<Video.Chapter> out = new ArrayList<>();
        double end = duration > 0 ? duration
                : Math.max(segs.get(segs.size() - 1).end,
                        chapters.isEmpty() ? 0 : chapters.get(chapters.size() - 1).end);
        // Build a timeline of pieces: chapter pieces and sponsor pieces.
        List<double[]> cuts = new ArrayList<>();
        cuts.add(new double[]{0, end});
        for (Segment s : segs) {
            List<double[]> next = new ArrayList<>();
            for (double[] piece : cuts) {
                if (s.end <= piece[0] || s.start >= piece[1]) { next.add(piece); continue; }
                if (s.start > piece[0]) next.add(new double[]{piece[0], s.start});
                if (s.end < piece[1]) next.add(new double[]{s.end, piece[1]});
            }
            cuts = next;
        }
        // Merge pieces + segments into one sorted timeline.
        List<Video.Chapter> timeline = new ArrayList<>();
        for (double[] piece : cuts) {
            // split piece by chapter boundaries inside it
            List<Double> bounds = new ArrayList<>();
            bounds.add(piece[0]);
            for (Video.Chapter c : chapters)
                if (c.start > piece[0] && c.start < piece[1]) bounds.add(c.start);
            bounds.add(piece[1]);
            Collections.sort(bounds);
            for (int i = 0; i + 1 < bounds.size(); i++) {
                double s = bounds.get(i), e = bounds.get(i + 1);
                if (e - s < 0.001) continue;
                String title = "";
                for (Video.Chapter c : chapters)
                    if (s >= c.start - 0.001 && s < c.end) title = c.title;
                timeline.add(new Video.Chapter(s, e, title));
            }
        }
        for (Segment s : segs)
            timeline.add(new Video.Chapter(s.start, Math.min(s.end, end),
                    "[SponsorBlock]: " + categoryName(s.category)));
        timeline.sort(Comparator.comparingDouble(c -> c.start));
        for (Video.Chapter c : timeline)
            if (c.end > c.start) out.add(c);
        return out;
    }
}
