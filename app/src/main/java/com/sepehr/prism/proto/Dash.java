package com.sepehr.prism.proto;

import com.sepehr.prism.engine.RateLimiter;
import com.sepehr.prism.engine.Sink;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import javax.xml.parsers.DocumentBuilderFactory;
import org.w3c.dom.*;

/**
 * MPEG-DASH (ISO 23009-1) basics, mirroring upstream media/dash.rs scope:
 * static MPDs fully (SegmentTemplate with $Number$/$Time$, @duration and
 * SegmentTimeline, SegmentList, SegmentBase), dynamic (live) MPDs by
 * polling and recording new segments until stopped or the presentation
 * ends. Video and audio are separate files ("&lt;name&gt;.mp4" +
 * "&lt;name&gt;.audio.m4a"); muxing arrives with ffmpeg in Phase 4.
 * ContentProtection (DRM) representations are rejected clearly.
 * Multi-period MPDs use the first period (documented limit).
 */
public final class Dash {
    private Dash() {}

    public static final class Representation {
        public String id = "", mimeType = "", codecs = "", lang = "";
        public long bandwidth;
        public int width, height;
        public boolean audio;
        public String label() {
            StringBuilder b = new StringBuilder();
            if (audio) b.append("Audio");
            else if (height > 0) b.append(height).append('p');
            else b.append(id.isEmpty() ? "Video" : id);
            if (bandwidth > 0)
                b.append(" · ").append(String.format(Locale.US, "%.1f Mbps",
                        bandwidth / 1_000_000.0));
            if (!codecs.isEmpty()) b.append(" · ").append(codecs);
            if (!lang.isEmpty()) b.append(" · ").append(lang);
            return b.toString();
        }
    }

    public static final class SegmentRef {
        public String url;
        public long rangeStart = -1, rangeEnd = -1;
        public boolean init;
        public long number = -1, time = -1;
    }

    static final class Template {
        String media, initialization;
        long timescale = 1, duration, startNumber = 1;
        long presentationTimeOffset;
        List<long[]> timeline; // [t, d, r]
        Template copy() {
            Template t = new Template();
            t.media = media; t.initialization = initialization;
            t.timescale = timescale; t.duration = duration;
            t.startNumber = startNumber;
            t.presentationTimeOffset = presentationTimeOffset;
            t.timeline = timeline;
            return t;
        }
        void mergeFrom(Template o) {
            if (o == null) return;
            if (o.media != null) media = o.media;
            if (o.initialization != null) initialization = o.initialization;
            if (o.timescale != 1) timescale = o.timescale;
            if (o.duration != 0) duration = o.duration;
            if (o.startNumber != 1) startNumber = o.startNumber;
            if (o.presentationTimeOffset != 0)
                presentationTimeOffset = o.presentationTimeOffset;
            if (o.timeline != null) timeline = o.timeline;
        }
    }

    static final class AdaptSet {
        String contentType = "", mimeType = "", lang = "";
        Template template;
        String baseUrl;
        boolean protectedContent;
        List<Rep> reps = new ArrayList<>();
    }

    static final class Rep {
        Representation info = new Representation();
        Template template;
        String baseUrl;
        // SegmentList
        String listInitUrl; long listInitStart = -1, listInitEnd = -1;
        List<SegmentRef> listSegments;
        // SegmentBase
        String baseInitUrl; long baseInitStart = -1, baseInitEnd = -1;
        boolean segmentBase;
        boolean protectedContent;
    }

    public static final class Mpd {
        public boolean dynamic;
        public double durationSeconds = -1;   // mediaPresentationDuration
        public double minUpdatePeriod = -1;
        public long availabilityStartMs = -1;
        public String baseUrl;
        final List<AdaptSet> sets = new ArrayList<>();
        double periodDuration = -1;

        public List<Representation> videoReps() { return reps(false); }
        public List<Representation> audioReps() { return reps(true); }
        private List<Representation> reps(boolean audio) {
            List<Representation> out = new ArrayList<>();
            for (AdaptSet set : sets) {
                if (isAudio(set) != audio) continue;
                for (Rep r : set.reps) out.add(r.info);
            }
            return out;
        }
        private boolean isAudio(AdaptSet set) {
            return set.contentType.equals("audio")
                    || set.mimeType.startsWith("audio");
        }
        Rep findRep(String id, boolean audio) {
            Rep best = null;
            for (AdaptSet set : sets) {
                if (isAudio(set) != audio) continue;
                for (Rep r : set.reps) {
                    if (id != null && !id.isEmpty() && r.info.id.equals(id))
                        return r;
                    if (best == null || r.info.bandwidth > best.info.bandwidth)
                        best = r;
                }
            }
            return best;
        }
    }

    // ------------------------------------------------------------ parsing
    public static Mpd parse(String xml, String mpdUrl) throws IOException {
        Document doc;
        try {
            DocumentBuilderFactory f = DocumentBuilderFactory.newInstance();
            f.setNamespaceAware(false);
            try { f.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true); }
            catch (Exception ignored) {}
            doc = f.newDocumentBuilder().parse(new ByteArrayInputStream(
                    xml.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IOException("cannot parse MPD: " + e.getMessage());
        }
        Element root = doc.getDocumentElement();
        if (root == null || !root.getTagName().endsWith("MPD"))
            throw new IOException("not an MPD document");
        Mpd mpd = new Mpd();
        mpd.dynamic = "dynamic".equals(attr(root, "type"));
        mpd.durationSeconds = parseIsoDuration(attr(root, "mediaPresentationDuration"));
        mpd.minUpdatePeriod = parseIsoDuration(attr(root, "minimumUpdatePeriod"));
        String ast = attr(root, "availabilityStartTime");
        if (ast != null) mpd.availabilityStartMs = parseIsoTime(ast);
        mpd.baseUrl = childBaseUrl(root, mpdUrl);

        Element period = firstChild(root, "Period");
        if (period == null) throw new IOException("MPD has no Period");
        mpd.periodDuration = parseIsoDuration(attr(period, "duration"));
        if (mpd.periodDuration < 0) mpd.periodDuration = mpd.durationSeconds;
        String periodBase = childBaseUrl(period, mpd.baseUrl);
        Template periodTemplate = templateOf(period);

        for (Element setEl : children(period, "AdaptationSet")) {
            AdaptSet set = new AdaptSet();
            set.contentType = orEmpty(attr(setEl, "contentType"));
            set.mimeType = orEmpty(attr(setEl, "mimeType"));
            set.lang = orEmpty(attr(setEl, "lang"));
            set.baseUrl = childBaseUrl(setEl, periodBase);
            set.template = templateOf(setEl);
            set.protectedContent = firstChild(setEl, "ContentProtection") != null;
            for (Element repEl : children(setEl, "Representation")) {
                Rep rep = new Rep();
                rep.info.id = orEmpty(attr(repEl, "id"));
                rep.info.bandwidth = parseLong(attr(repEl, "bandwidth"));
                rep.info.width = (int) parseLong(attr(repEl, "width"));
                rep.info.height = (int) parseLong(attr(repEl, "height"));
                rep.info.codecs = orEmpty(attr(repEl, "codecs"));
                rep.info.mimeType = orEmpty(attr(repEl, "mimeType"));
                if (rep.info.mimeType.isEmpty()) rep.info.mimeType = set.mimeType;
                rep.info.lang = set.lang;
                rep.info.audio = mpd.isAudio(set)
                        || rep.info.mimeType.startsWith("audio");
                rep.baseUrl = childBaseUrl(repEl, set.baseUrl);
                rep.template = templateOf(repEl);
                rep.protectedContent = set.protectedContent
                        || firstChild(repEl, "ContentProtection") != null;
                Element list = firstChild(repEl, "SegmentList");
                if (list == null) list = firstChild(setEl, "SegmentList");
                if (list != null) parseSegmentList(list, rep);
                Element base = firstChild(repEl, "SegmentBase");
                if (base != null) {
                    rep.segmentBase = true;
                    Element init = firstChild(base, "Initialization");
                    if (init != null) {
                        String src = attr(init, "sourceURL");
                        rep.baseInitUrl = src == null ? rep.baseUrl
                                : Proto.resolve(rep.baseUrl, src);
                        long[] range = parseRange(attr(init, "range"));
                        rep.baseInitStart = range[0]; rep.baseInitEnd = range[1];
                    }
                }
                // Period/set-level SegmentTemplate inheritance.
                Template merged = new Template();
                merged.mergeFrom(periodTemplate);
                merged.mergeFrom(set.template);
                merged.mergeFrom(rep.template);
                rep.template = merged.media == null && merged.initialization == null
                        ? null : merged;
                set.reps.add(rep);
            }
            if (!set.reps.isEmpty()) mpd.sets.add(set);
        }
        if (mpd.sets.isEmpty()) throw new IOException("MPD has no adaptation sets");
        return mpd;
    }

    private static void parseSegmentList(Element list, Rep rep) {
        Element init = firstChild(list, "Initialization");
        if (init != null) {
            String src = attr(init, "sourceURL");
            if (src != null) rep.listInitUrl = Proto.resolve(rep.baseUrl, src);
            long[] range = parseRange(attr(init, "mediaRange"));
            rep.listInitStart = range[0]; rep.listInitEnd = range[1];
        }
        rep.listSegments = new ArrayList<>();
        for (Element seg : children(list, "SegmentURL")) {
            SegmentRef ref = new SegmentRef();
            String media = attr(seg, "media");
            ref.url = media == null ? rep.baseUrl : Proto.resolve(rep.baseUrl, media);
            long[] range = parseRange(attr(seg, "mediaRange"));
            ref.rangeStart = range[0]; ref.rangeEnd = range[1];
            rep.listSegments.add(ref);
        }
    }

    private static Template templateOf(Element parent) {
        Element el = firstChild(parent, "SegmentTemplate");
        if (el == null) return null;
        Template t = new Template();
        t.media = attr(el, "media");
        t.initialization = attr(el, "initialization");
        t.timescale = Math.max(1, parseLong(attr(el, "timescale"), 1));
        t.duration = parseLong(attr(el, "duration"));
        t.startNumber = parseLong(attr(el, "startNumber"), 1);
        t.presentationTimeOffset = parseLong(attr(el, "presentationTimeOffset"));
        Element timeline = firstChild(el, "SegmentTimeline");
        if (timeline != null) {
            t.timeline = new ArrayList<>();
            long nextT = -1;
            for (Element s : children(timeline, "S")) {
                long tAttr = parseLong(attr(s, "t"), -1);
                long d = parseLong(attr(s, "d"));
                long r = parseLong(attr(s, "r"));
                long start = tAttr >= 0 ? tAttr : Math.max(0, nextT);
                t.timeline.add(new long[]{start, d, r});
                if (r >= 0) nextT = start + d * (r + 1);
            }
        }
        return t;
    }

    /** Expand a SegmentTemplate string ($RepresentationID$, $Bandwidth$,
     *  $Number$ / $Number%05d$, $Time$, $$). */
    public static String fillTemplate(String template, String repId,
                                      long bandwidth, long number, long time) {
        StringBuilder out = new StringBuilder();
        int i = 0;
        while (i < template.length()) {
            char c = template.charAt(i);
            if (c != '$') { out.append(c); i++; continue; }
            int end = template.indexOf('$', i + 1);
            if (end < 0) { out.append(template.substring(i)); break; }
            String token = template.substring(i + 1, end);
            if (token.isEmpty()) { out.append('$'); i = end + 1; continue; }
            String name = token;
            String format = null;
            int pct = token.indexOf('%');
            if (pct >= 0) {
                name = token.substring(0, pct);
                format = token.substring(pct);
            }
            switch (name) {
                case "RepresentationID": out.append(repId); break;
                case "Bandwidth": out.append(formatNumber(bandwidth, format)); break;
                case "Number": out.append(formatNumber(number, format)); break;
                case "Time": out.append(formatNumber(time, format)); break;
                default: out.append('$').append(token).append('$'); break;
            }
            i = end + 1;
        }
        return out.toString();
    }

    private static String formatNumber(long value, String format) {
        if (format == null) return String.valueOf(value);
        try { return String.format(Locale.US, format, value); }
        catch (Exception e) { return String.valueOf(value); }
    }

    /** Segment list for one representation of a static MPD (init first). */
    public static List<SegmentRef> segments(Mpd mpd, Representation info)
            throws IOException {
        Rep rep = mpd.findRep(info.id, info.audio);
        if (rep == null) throw new IOException("representation not found");
        return segments(mpd, rep, Long.MAX_VALUE);
    }

    static List<SegmentRef> segments(Mpd mpd, Rep rep, long maxNumber)
            throws IOException {
        if (rep.protectedContent)
            throw new IOException("this stream is DRM-protected (ContentProtection)");
        List<SegmentRef> out = new ArrayList<>();
        if (rep.listSegments != null) {
            if (rep.listInitUrl != null) {
                SegmentRef init = new SegmentRef();
                init.url = rep.listInitUrl;
                init.rangeStart = rep.listInitStart;
                init.rangeEnd = rep.listInitEnd;
                init.init = true;
                out.add(init);
            }
            if (rep.listSegments.size() > 200_000)
                throw new IOException("too many DASH segments");
            out.addAll(rep.listSegments);
            return out;
        }
        if (rep.segmentBase) {
            SegmentRef whole = new SegmentRef();
            whole.url = rep.baseUrl;
            whole.init = false;
            out.add(whole);
            return out;
        }
        Template t = rep.template;
        if (t == null || t.media == null)
            throw new IOException("representation has no segment information");
        if (t.initialization != null) {
            SegmentRef init = new SegmentRef();
            init.url = Proto.resolve(rep.baseUrl, fillTemplate(t.initialization,
                    rep.info.id, rep.info.bandwidth, t.startNumber, 0));
            init.init = true;
            out.add(init);
        }
        double periodSeconds = mpd.periodDuration;
        if (t.timeline != null) {
            long number = t.startNumber;
            for (int i = 0; i < t.timeline.size(); i++) {
                long[] s = t.timeline.get(i);
                long start = s[0], d = s[1], r = s[2];
                long count;
                if (r >= 0) count = r + 1;
                else {
                    long until;
                    if (i + 1 < t.timeline.size()) until = t.timeline.get(i + 1)[0];
                    else if (periodSeconds > 0)
                        until = (long) (periodSeconds * t.timescale)
                                + t.presentationTimeOffset;
                    else until = start + d;
                    count = d > 0 ? Math.max(1, (until - start + d - 1) / d) : 1;
                }
                if (count > 100_000) throw new IOException(
                        "SegmentTimeline repeat too large: " + count);
                for (long k = 0; k < count && number <= maxNumber; k++) {
                    if (out.size() >= 200_000)
                        throw new IOException("too many DASH segments");
                    out.add(mediaRef(rep, t, number, start + k * d));
                    number++;
                }
            }
        } else if (t.duration > 0) {
            if (periodSeconds <= 0 && !mpd.dynamic)
                throw new IOException("SegmentTemplate without a period duration");
            double segSeconds = (double) t.duration / t.timescale;
            long count = periodSeconds > 0
                    ? (long) Math.ceil(periodSeconds / segSeconds - 1e-9)
                    : maxNumber - t.startNumber + 1;
            for (long k = 0; k < count; k++) {
                long number = t.startNumber + k;
                if (number > maxNumber) break;
                if (out.size() >= 200_000)
                    throw new IOException("too many DASH segments");
                long time = t.presentationTimeOffset + k * t.duration;
                out.add(mediaRef(rep, t, number, time));
            }
        } else {
            throw new IOException("SegmentTemplate without @duration or SegmentTimeline");
        }
        return out;
    }

    private static SegmentRef mediaRef(Rep rep, Template t, long number, long time) {
        SegmentRef ref = new SegmentRef();
        ref.url = Proto.resolve(rep.baseUrl, fillTemplate(t.media, rep.info.id,
                rep.info.bandwidth, number, time));
        ref.number = number;
        ref.time = time;
        return ref;
    }

    /** Highest segment number available now in a dynamic MPD (basics:
     *  availabilityStartTime + elapsed, minus one segment of safety). */
    static long availableNumber(Mpd mpd, Rep rep, long nowMs) {
        Template t = rep.template;
        if (t == null || t.duration <= 0 || mpd.availabilityStartMs < 0)
            return t == null ? 0 : t.startNumber;
        double segSeconds = (double) t.duration / t.timescale;
        double elapsed = (nowMs - mpd.availabilityStartMs) / 1000.0;
        long count = (long) Math.floor(elapsed / segSeconds);
        return t.startNumber + Math.max(0, count - 1);
    }

    // ------------------------------------------------------------ helpers
    static String attr(Element el, String name) {
        return el.hasAttribute(name) ? el.getAttribute(name) : null;
    }
    static String orEmpty(String s) { return s == null ? "" : s; }
    static long parseLong(String s) { return parseLong(s, 0); }
    static long parseLong(String s, long def) {
        if (s == null) return def;
        try { return Long.parseLong(s.trim()); } catch (Exception e) { return def; }
    }
    static long[] parseRange(String s) {
        if (s == null || !s.contains("-")) return new long[]{-1, -1};
        String[] p = s.split("-");
        return new long[]{parseLong(p[0], -1),
                p.length > 1 ? parseLong(p[1], -1) : -1};
    }
    static List<Element> children(Element parent, String tag) {
        List<Element> out = new ArrayList<>();
        NodeList nodes = parent.getChildNodes();
        for (int i = 0; i < nodes.getLength(); i++) {
            Node n = nodes.item(i);
            if (n instanceof Element) {
                String name = ((Element) n).getTagName();
                int colon = name.indexOf(':');
                if (colon >= 0) name = name.substring(colon + 1);
                if (name.equals(tag)) out.add((Element) n);
            }
        }
        return out;
    }
    static Element firstChild(Element parent, String tag) {
        List<Element> c = children(parent, tag);
        return c.isEmpty() ? null : c.get(0);
    }
    static String childBaseUrl(Element parent, String fallback) {
        Element base = firstChild(parent, "BaseURL");
        if (base == null) return fallback;
        String text = base.getTextContent();
        if (text == null || text.trim().isEmpty()) return fallback;
        return Proto.resolve(fallback, text.trim());
    }

    /** ISO 8601 duration (PT1H2M3.5S, P1DT2H) to seconds; -1 if absent. */
    public static double parseIsoDuration(String s) {
        if (s == null || s.isEmpty()) return -1;
        try {
            String t = s.trim().toUpperCase(Locale.ROOT);
            if (!t.startsWith("P")) return -1;
            double total = 0;
            int i = 1;
            boolean inTime = false;
            while (i < t.length()) {
                if (t.charAt(i) == 'T') { inTime = true; i++; continue; }
                int j = i;
                while (j < t.length()
                        && (Character.isDigit(t.charAt(j)) || t.charAt(j) == '.'
                            || t.charAt(j) == ',')) j++;
                if (j == i || j >= t.length()) return -1;
                double value = Double.parseDouble(
                        t.substring(i, j).replace(',', '.'));
                char unit = t.charAt(j);
                switch (unit) {
                    case 'W': total += value * 7 * 86400; break;
                    case 'D': total += value * 86400; break;
                    case 'H': total += value * 3600; break;
                    case 'M': total += value * (inTime ? 60 : 30.0 * 86400); break;
                    case 'Y': total += value * 365.0 * 86400; break;
                    case 'S': total += value; break;
                    default: return -1;
                }
                i = j + 1;
            }
            return total;
        } catch (Exception e) { return -1; }
    }

    static long parseIsoTime(String s) {
        try {
            String t = s.trim();
            // 2026-01-01T00:00:00Z / with offset — java.time is API 26+.
            return java.time.Instant.parse(t).toEpochMilli();
        } catch (Exception e) {
            try {
                return java.time.OffsetDateTime.parse(s.trim())
                        .toInstant().toEpochMilli();
            } catch (Exception e2) { return -1; }
        }
    }

    /** Best representation at/under maxHeight (0 = best), upstream rule. */
    public static Representation choose(List<Representation> reps, int maxHeight) {
        Representation best = null;
        for (Representation r : reps) {
            if (maxHeight > 0 && r.height > maxHeight) continue;
            if (best == null || r.bandwidth > best.bandwidth) best = r;
        }
        if (best == null)
            for (Representation r : reps)
                if (best == null || r.height < best.height) best = r;
        return best;
    }

    // ------------------------------------------------------------ runner
    public static final class Runner extends Proto.BaseRunner {
        public final String url;
        public final Proto.Fetcher fetcher;
        public final Sink sink, audioSink;
        public final int connections, maxHeight;
        public final String videoRepId, audioRepId; // "" = choose
        public final boolean audioOnly;
        private int doneSegments, audioDoneSegments;
        private long doneBytes, audioDoneBytes;
        private long lastNumber = -1, audioLastNumber = -1;

        public Runner(String url, Proto.Fetcher fetcher, Sink sink, Sink audioSink,
                      int connections, long speedLimit, List<RateLimiter> extra,
                      int maxHeight, String videoRepId, String audioRepId,
                      boolean audioOnly, String resumeState, Proto.Events events) {
            super(events, speedLimit, extra);
            this.url = url;
            this.fetcher = fetcher;
            this.sink = sink;
            this.audioSink = audioSink;
            this.connections = Math.max(1, connections);
            this.maxHeight = maxHeight;
            this.videoRepId = videoRepId == null ? "" : videoRepId;
            this.audioRepId = audioRepId == null ? "" : audioRepId;
            this.audioOnly = audioOnly;
            Map<String, String> resume = Proto.decodeState(resumeState);
            doneSegments = Proto.stateInt(resume, "doneSegments", 0);
            audioDoneSegments = Proto.stateInt(resume, "audioDoneSegments", 0);
            doneBytes = Proto.stateLong(resume, "doneBytes", 0);
            audioDoneBytes = Proto.stateLong(resume, "audioDoneBytes", 0);
            lastNumber = Proto.stateLong(resume, "lastNumber", -1);
            audioLastNumber = Proto.stateLong(resume, "audioLastNumber", -1);
        }

        @Override public String state() {
            Map<String, String> s = new LinkedHashMap<>();
            s.put("kind", "dash");
            s.put("videoRepId", videoRepId);
            s.put("audioRepId", audioRepId);
            s.put("doneSegments", String.valueOf(doneSegments));
            s.put("audioDoneSegments", String.valueOf(audioDoneSegments));
            s.put("doneBytes", String.valueOf(doneBytes));
            s.put("audioDoneBytes", String.valueOf(audioDoneBytes));
            s.put("lastNumber", String.valueOf(lastNumber));
            s.put("audioLastNumber", String.valueOf(audioLastNumber));
            return Proto.encodeState(s);
        }

        @Override protected void closeSinks() throws Exception {
            try { sink.close(); } finally {
                if (audioSink != null) audioSink.close();
            }
        }

        @Override protected void run() throws Exception {
            Mpd mpd = fetchMpd();
            Representation video = audioOnly ? null
                    : pickRep(mpd, false, videoRepId);
            Representation audio = pickRep(mpd, true, audioRepId);
            if (video == null && audio == null)
                throw new IOException("MPD has no usable representation");
            events.onProbed(-1, true);
            activeConns = connections;
            downloadedBytes.set(doneBytes + audioDoneBytes);
            progress();

            if (!mpd.dynamic) {
                if (video != null)
                    downloadTrack(segments(mpd, video), sink, false);
                if (audio != null && audioSink != null)
                    downloadTrack(segments(mpd, audio), audioSink, true);
                finish();
                return;
            }
            // Dynamic: record segments as they become available until the
            // user stops (finalizes as completed) or duration is reached.
            while (true) {
                Mpd current = mpd;
                boolean any = false;
                if (video != null) {
                    Rep rep = current.findRep(video.id, false);
                    long upTo = availableNumber(current, rep,
                            System.currentTimeMillis());
                    List<SegmentRef> fresh = freshSegments(current, rep, upTo,
                            lastNumber, doneSegments == 0);
                    if (!fresh.isEmpty()) {
                        downloadTrack(fresh, sink, false, true);
                        any = true;
                    }
                }
                if (audio != null && audioSink != null) {
                    Rep rep = current.findRep(audio.id, true);
                    long upTo = availableNumber(current, rep,
                            System.currentTimeMillis());
                    List<SegmentRef> fresh = freshSegments(current, rep, upTo,
                            audioLastNumber, audioDoneSegments == 0);
                    if (!fresh.isEmpty()) {
                        downloadTrack(fresh, audioSink, true, true);
                        any = true;
                    }
                }
                if (stopRequested()) break;
                if (current.durationSeconds > 0
                        && current.availabilityStartMs > 0
                        && System.currentTimeMillis() > current.availabilityStartMs
                                + current.durationSeconds * 1000)
                    break;
                double wait = current.minUpdatePeriod > 0
                        ? Math.min(current.minUpdatePeriod, 10) : 4;
                sleepInterruptibly((long) (wait * 1000));
                if (stopRequested()) break;
                try { mpd = fetchMpd(); } catch (Exception ignored) { mpd = current; }
            }
            finish();
        }

        private List<SegmentRef> freshSegments(Mpd mpd, Rep rep, long upTo,
                                               long afterNumber, boolean includeInit)
                throws IOException {
            List<SegmentRef> all = segments(mpd, rep, upTo);
            List<SegmentRef> fresh = new ArrayList<>();
            for (SegmentRef ref : all) {
                if (ref.init) { if (includeInit) fresh.add(ref); }
                else if (ref.number > afterNumber) fresh.add(ref);
            }
            return fresh;
        }

        private Representation pickRep(Mpd mpd, boolean audio, String wantedId) {
            List<Representation> reps = audio ? mpd.audioReps() : mpd.videoReps();
            if (reps.isEmpty()) return null;
            if (wantedId != null && !wantedId.isEmpty())
                for (Representation r : reps)
                    if (r.id.equals(wantedId)) return r;
            return audio ? reps.get(0) : choose(reps, maxHeight);
        }

        private Mpd fetchMpd() throws IOException {
            Proto.FetchResult r = fetcher.open(url, null, -1, -1);
            if (r.code >= 400) {
                r.close();
                throw new IOException("HTTP " + r.code + " for MPD");
            }
            return parse(r.readText(), r.finalUrl);
        }

        private void finish() throws IOException {
            sink.sync();
            if (audioSink != null) audioSink.sync();
            totalBytes = doneBytes + audioDoneBytes;
            downloadedBytes.set(totalBytes);
            progress();
            checkpoint();
            reportCompleted(totalBytes);
        }

        private void downloadTrack(List<SegmentRef> segments, Sink out,
                                   boolean audio) throws Exception {
            downloadTrack(segments, out, audio, false);
        }

        private void downloadTrack(final List<SegmentRef> segments,
                                   final Sink out, final boolean audio,
                                   boolean liveBatch) throws Exception {
            int from = liveBatch ? 0
                    : (audio ? audioDoneSegments : doneSegments);
            long offset = audio ? audioDoneBytes : doneBytes;
            if (out.length() > offset) out.setLength(offset);
            final long[] lastCheckpoint = {System.currentTimeMillis()};
            final long[] lastProgress = {0};
            Proto.SegmentWindow.run(from, segments.size(), connections,
                    index -> fetchSegment(segments.get(index)),
                    out, offset,
                    (index, bytes) -> {
                        if (audio) {
                            audioDoneSegments = liveBatch
                                    ? audioDoneSegments + 1 : index + 1;
                            audioDoneBytes += bytes;
                            long n = segments.get(index).number;
                            if (n > audioLastNumber) audioLastNumber = n;
                        } else {
                            doneSegments = liveBatch ? doneSegments + 1 : index + 1;
                            doneBytes += bytes;
                            long n = segments.get(index).number;
                            if (n > lastNumber) lastNumber = n;
                        }
                        downloadedBytes.set(doneBytes + audioDoneBytes);
                        long now = System.currentTimeMillis();
                        if (now - lastCheckpoint[0] >= 2000) {
                            out.sync();
                            checkpoint();
                            lastCheckpoint[0] = now;
                        }
                        if (now - lastProgress[0] >= 250) {
                            progress();
                            lastProgress[0] = now;
                        }
                    },
                    () -> stopRequested());
            out.sync();
            checkpoint();
        }

        byte[] fetchSegment(SegmentRef ref) throws Exception {
            Proto.FetchResult r = fetcher.open(ref.url, null,
                    ref.rangeStart, ref.rangeEnd);
            if (r.code >= 400) {
                r.close();
                throw new IOException("HTTP " + r.code + " for segment " + ref.url);
            }
            byte[] data = r.readAll();
            if (ref.rangeStart >= 0 && r.code == 200
                    && ref.rangeEnd >= ref.rangeStart
                    && ref.rangeStart < data.length
                    && data.length > ref.rangeEnd - ref.rangeStart + 1) {
                data = Arrays.copyOfRange(data, (int) ref.rangeStart,
                        (int) Math.min(data.length, ref.rangeEnd + 1));
            }
            if (!throttle(Math.max(1, data.length)))
                throw new InterruptedException("paused");
            return data;
        }
    }

    public static Mpd probe(Proto.Fetcher fetcher, String url) throws IOException {
        Proto.FetchResult r = fetcher.open(url, null, -1, -1);
        if (r.code >= 400) {
            r.close();
            throw new IOException("HTTP " + r.code);
        }
        return parse(r.readText(), r.finalUrl);
    }
}
