package com.sepehr.prism.proto;

import com.sepehr.prism.engine.RateLimiter;
import com.sepehr.prism.engine.Sink;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * HLS (RFC 8216): master/media playlist parsing, variant + audio-rendition
 * selection (upstream prism-engine media/hls.rs behaviour), AES-128 segment
 * decryption, EXT-X-MAP fMP4 init segments, EXT-X-BYTERANGE segments,
 * parallel segment fetch with in-order assembly, resume from persisted
 * segment state, and live recording.
 *
 * Output is the concatenated stream: .ts for MPEG-TS playlists, .mp4 for
 * fMP4 (EXT-X-MAP). Separate audio renditions go to a second file
 * ("&lt;name&gt;.audio.…") — muxing into one MP4 arrives with ffmpeg in
 * Phase 4; {@link MuxerHook} is the seam it will plug into.
 *
 * Live playlists (no EXT-X-ENDLIST) are recorded until the user stops
 * (pause finalizes the recording as completed) or the playlist ends.
 * SAMPLE-AES / DRM key formats are rejected with a clear error.
 */
public final class Hls {
    private Hls() {}

    /** Phase 4 ffmpeg remux seam; null hook = keep the raw stream file. */
    public interface MuxerHook {
        void mux(Sink video, Sink audioOrNull, String outputName) throws Exception;
    }
    public static volatile MuxerHook muxerHook;

    // ------------------------------------------------------------ model
    public static final class Variant {
        public String url;
        public long bandwidth, averageBandwidth;
        public int width, height;
        public String codecs = "", audioGroup = "", name = "";
        public double frameRate;
        public boolean audioOnly() {
            return height == 0 && !codecs.isEmpty()
                    && !codecs.contains("avc") && !codecs.contains("hev")
                    && !codecs.contains("hvc") && !codecs.contains("vp")
                    && !codecs.contains("av01");
        }
        public String label() {
            StringBuilder b = new StringBuilder();
            if (height > 0) b.append(height).append('p');
            else if (audioOnly()) b.append("Audio");
            else b.append("Stream");
            if (bandwidth > 0)
                b.append(" · ").append(String.format(Locale.US, "%.1f Mbps",
                        bandwidth / 1_000_000.0));
            if (!codecs.isEmpty()) b.append(" · ").append(codecs);
            return b.toString();
        }
    }

    public static final class Rendition {
        public String type = "", groupId = "", name = "", language = "", uri;
        public boolean isDefault, autoselect;
    }

    public static final class Master {
        public List<Variant> variants = new ArrayList<>();
        public List<Rendition> renditions = new ArrayList<>();
    }

    public static final class Segment {
        public String url;
        public double duration;
        public long byteRangeLength = -1, byteRangeOffset = -1;
        public String keyUrl;        // null = clear
        public byte[] keyIv;         // null = derive from sequence number
        public long sequence;
        public boolean init;         // EXT-X-MAP init segment
        public boolean discontinuity;
    }

    public static final class Media {
        public List<Segment> segments = new ArrayList<>();
        public boolean endList;
        public double targetDuration;
        public long mediaSequence;
        public boolean fmp4;
        public double totalDuration() {
            double t = 0;
            for (Segment s : segments) if (!s.init) t += s.duration;
            return t;
        }
    }

    // ------------------------------------------------------------ parsing
    static Map<String, String> attributes(String text) {
        Map<String, String> out = new LinkedHashMap<>();
        int i = 0;
        while (i < text.length()) {
            int eq = text.indexOf('=', i);
            if (eq < 0) break;
            String key = text.substring(i, eq).trim();
            String value;
            if (eq + 1 < text.length() && text.charAt(eq + 1) == '"') {
                int end = text.indexOf('"', eq + 2);
                if (end < 0) end = text.length();
                value = text.substring(eq + 2, end);
                i = end + 1;
                if (i < text.length() && text.charAt(i) == ',') i++;
            } else {
                int end = text.indexOf(',', eq);
                if (end < 0) end = text.length();
                value = text.substring(eq + 1, end).trim();
                i = end + 1;
            }
            out.put(key, value);
        }
        return out;
    }

    public static boolean isMaster(String text) {
        return text.contains("#EXT-X-STREAM-INF");
    }

    public static Master parseMaster(String text, String baseUrl) {
        Master m = new Master();
        Variant pending = null;
        for (String raw : text.split("\n")) {
            String line = raw.trim();
            if (line.startsWith("#EXT-X-MEDIA:")) {
                Map<String, String> a = attributes(line.substring(13));
                Rendition r = new Rendition();
                r.type = a.getOrDefault("TYPE", "");
                r.groupId = a.getOrDefault("GROUP-ID", "");
                r.name = a.getOrDefault("NAME", "");
                r.language = a.getOrDefault("LANGUAGE", "");
                r.uri = a.containsKey("URI") ? Proto.resolve(baseUrl, a.get("URI")) : null;
                r.isDefault = "YES".equals(a.get("DEFAULT"));
                r.autoselect = "YES".equals(a.get("AUTOSELECT"));
                m.renditions.add(r);
            } else if (line.startsWith("#EXT-X-STREAM-INF:")) {
                Map<String, String> a = attributes(line.substring(18));
                pending = new Variant();
                pending.bandwidth = parseLong(a.get("BANDWIDTH"));
                pending.averageBandwidth = parseLong(a.get("AVERAGE-BANDWIDTH"));
                String res = a.get("RESOLUTION");
                if (res != null && res.contains("x")) {
                    String[] wh = res.split("x");
                    pending.width = (int) parseLong(wh[0]);
                    pending.height = wh.length > 1 ? (int) parseLong(wh[1]) : 0;
                }
                pending.codecs = a.getOrDefault("CODECS", "");
                pending.audioGroup = a.getOrDefault("AUDIO", "");
                pending.name = a.getOrDefault("NAME", "");
                try { pending.frameRate = Double.parseDouble(
                        a.getOrDefault("FRAME-RATE", "0")); }
                catch (Exception ignored) {}
            } else if (!line.isEmpty() && !line.startsWith("#") && pending != null) {
                pending.url = Proto.resolve(baseUrl, line);
                m.variants.add(pending);
                pending = null;
            }
        }
        return m;
    }

    public static Media parseMedia(String text, String baseUrl) throws IOException {
        Media m = new Media();
        long sequence = 0;
        double duration = 0;
        long byteRangeLength = -1, byteRangeOffset = -1, nextByteOffset = -1;
        String keyUrl = null;
        byte[] keyIv = null;
        String mapUrl = null;
        long mapRangeLength = -1, mapRangeOffset = -1;
        String mapKeyUrl = null;
        byte[] mapKeyIv = null;
        boolean mapPending = false, discontinuity = false;
        for (String raw : text.split("\n")) {
            String line = raw.trim();
            if (line.startsWith("#EXT-X-TARGETDURATION:")) {
                try { m.targetDuration = Double.parseDouble(line.substring(22)); }
                catch (Exception ignored) {}
            } else if (line.startsWith("#EXT-X-MEDIA-SEQUENCE:")) {
                sequence = parseLong(line.substring(22));
                m.mediaSequence = sequence;
            } else if (line.equals("#EXT-X-ENDLIST")) {
                m.endList = true;
            } else if (line.startsWith("#EXTINF:")) {
                String v = line.substring(8);
                int comma = v.indexOf(',');
                try { duration = Double.parseDouble(
                        comma >= 0 ? v.substring(0, comma) : v); }
                catch (Exception ignored) { duration = 0; }
            } else if (line.startsWith("#EXT-X-BYTERANGE:")) {
                long[] br = parseByteRange(line.substring(17));
                byteRangeLength = br[0];
                byteRangeOffset = br[1] >= 0 ? br[1] : nextByteOffset;
            } else if (line.startsWith("#EXT-X-KEY:")) {
                Map<String, String> a = attributes(line.substring(11));
                String method = a.getOrDefault("METHOD", "NONE");
                if (method.equals("NONE")) {
                    keyUrl = null; keyIv = null;
                } else if (method.equals("AES-128")) {
                    String uri = a.get("URI");
                    if (uri == null) throw new IOException("AES-128 key without URI");
                    keyUrl = Proto.resolve(baseUrl, uri);
                    try {
                        keyIv = a.containsKey("IV") ? parseIv(a.get("IV")) : null;
                    } catch (IllegalArgumentException e) {
                        throw new IOException(
                                "invalid AES-128 IV: " + a.get("IV"), e);
                    }
                } else {
                    throw new IOException(method
                            + " encrypted HLS is not supported (DRM)");
                }
            } else if (line.startsWith("#EXT-X-MAP:")) {
                Map<String, String> a = attributes(line.substring(11));
                String uri = a.get("URI");
                if (uri == null) throw new IOException("EXT-X-MAP without URI");
                String resolved = Proto.resolve(baseUrl, uri);
                long[] br = a.containsKey("BYTERANGE")
                        ? parseByteRange(a.get("BYTERANGE"))
                        : new long[]{-1, -1};
                // A repeated MAP for the same init segment is not re-written.
                if (!resolved.equals(mapUrl) || br[0] != mapRangeLength
                        || br[1] != mapRangeOffset) {
                    mapUrl = resolved;
                    mapRangeLength = br[0];
                    mapRangeOffset = br[1];
                    mapKeyUrl = keyUrl;
                    mapKeyIv = keyIv;
                    mapPending = true;
                    m.fmp4 = true;
                }
            } else if (line.equals("#EXT-X-DISCONTINUITY")) {
                discontinuity = true;
            } else if (!line.isEmpty() && !line.startsWith("#")) {
                if (mapPending) {
                    Segment init = new Segment();
                    init.url = mapUrl;
                    init.init = true;
                    init.byteRangeLength = mapRangeLength;
                    init.byteRangeOffset = mapRangeOffset;
                    init.keyUrl = mapKeyUrl;
                    init.keyIv = mapKeyIv;
                    init.sequence = sequence;
                    m.segments.add(init);
                    mapPending = false;
                }
                Segment s = new Segment();
                s.url = Proto.resolve(baseUrl, line);
                s.duration = duration;
                s.byteRangeLength = byteRangeLength;
                s.byteRangeOffset = byteRangeOffset;
                s.keyUrl = keyUrl;
                s.keyIv = keyIv;
                s.sequence = sequence;
                s.discontinuity = discontinuity;
                m.segments.add(s);
                if (byteRangeLength >= 0 && byteRangeOffset >= 0)
                    nextByteOffset = byteRangeOffset + byteRangeLength;
                byteRangeLength = -1;
                byteRangeOffset = -1;
                duration = 0;
                discontinuity = false;
                sequence++;
            }
        }
        return m;
    }

    static long[] parseByteRange(String text) {
        String t = text.trim().replace("\"", "");
        int at = t.indexOf('@');
        if (at < 0) return new long[]{parseLong(t), -1};
        return new long[]{parseLong(t.substring(0, at)),
                parseLong(t.substring(at + 1))};
    }

    static long parseLong(String s) {
        if (s == null) return 0;
        try { return Long.parseLong(s.trim()); } catch (Exception e) { return 0; }
    }

    public static byte[] parseIv(String hex) {
        byte[] raw = Proto.unhex(hex.trim());
        byte[] iv = new byte[16];
        int copy = Math.min(16, raw.length);
        System.arraycopy(raw, raw.length - copy, iv, 16 - copy, copy);
        return iv;
    }

    public static byte[] ivForSequence(long sequence) {
        byte[] iv = new byte[16];
        for (int i = 15; i >= 8; i--) {
            iv[i] = (byte) (sequence & 0xff);
            sequence >>= 8;
        }
        return iv;
    }

    public static byte[] decryptAes128(byte[] data, byte[] key, byte[] iv)
            throws IOException {
        try {
            Cipher cipher = Cipher.getInstance("AES/CBC/PKCS5Padding");
            cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key, "AES"),
                    new IvParameterSpec(iv));
            return cipher.doFinal(data);
        } catch (Exception e) {
            throw new IOException("AES-128 decryption failed (wrong key or "
                    + "corrupt segment)");
        }
    }

    // ------------------------------------------------------------ selection
    /** Upstream choose_variant: best bandwidth at or under maxHeight
     *  (0 = best overall); if none fits, the smallest above it. */
    public static int chooseVariant(List<Variant> variants, int maxHeight) {
        int best = -1;
        for (int i = 0; i < variants.size(); i++) {
            Variant v = variants.get(i);
            if (v.audioOnly()) continue;
            if (maxHeight > 0 && v.height > maxHeight) continue;
            if (best < 0 || v.bandwidth > variants.get(best).bandwidth) best = i;
        }
        if (best >= 0) return best;
        for (int i = 0; i < variants.size(); i++) {
            Variant v = variants.get(i);
            if (v.audioOnly()) continue;
            if (best < 0 || v.height < variants.get(best).height) best = i;
        }
        return best >= 0 ? best : 0;
    }

    /** Separate audio playlist for a variant, or null when audio is muxed
     *  into the variant (upstream choose_audio: default, then autoselect,
     *  then first; a rendition without URI means muxed). */
    public static Rendition chooseAudio(Master master, Variant variant) {
        List<Rendition> group = new ArrayList<>();
        for (Rendition r : master.renditions)
            if (r.type.equals("AUDIO") && r.groupId.equals(variant.audioGroup))
                group.add(r);
        if (group.isEmpty() && variant.audioGroup.isEmpty()) {
            // Playlists that list audio but forget the group link.
            boolean anyGroup = false;
            for (Variant v : master.variants) if (!v.audioGroup.isEmpty()) anyGroup = true;
            if (!anyGroup)
                for (Rendition r : master.renditions)
                    if (r.type.equals("AUDIO")) group.add(r);
        }
        if (group.isEmpty()) return null;
        Rendition pick = null;
        for (Rendition r : group) if (r.isDefault) { pick = r; break; }
        if (pick == null) for (Rendition r : group) if (r.autoselect) { pick = r; break; }
        if (pick == null) pick = group.get(0);
        return pick.uri == null ? null : pick;
    }

    // ------------------------------------------------------------ runner
    public static final class Runner extends Proto.BaseRunner {
        public final String url;
        public final Proto.Fetcher fetcher;
        public final Sink sink;
        public final Sink audioSink;      // may be null
        public final int connections;
        public final int maxHeight;       // preferred quality (settings)
        public final int variantIndex;    // -1 = choose by maxHeight
        public final boolean audioOnly;
        private final Map<String, String> resume;
        private final Map<String, byte[]> keyCache = new HashMap<>();
        private String variantUrl = "", audioUrl = "";
        private int doneSegments, audioDoneSegments;
        private long doneBytes, audioDoneBytes;
        private boolean live;
        private long lastSequence = -1;

        public Runner(String url, Proto.Fetcher fetcher, Sink sink, Sink audioSink,
                      int connections, long speedLimit, List<RateLimiter> extra,
                      int maxHeight, int variantIndex, boolean audioOnly,
                      String resumeState, Proto.Events events) {
            super(events, speedLimit, extra);
            this.url = url;
            this.fetcher = fetcher;
            this.sink = sink;
            this.audioSink = audioSink;
            this.connections = Math.max(1, connections);
            this.maxHeight = maxHeight;
            this.variantIndex = variantIndex;
            this.audioOnly = audioOnly;
            this.resume = Proto.decodeState(resumeState);
            variantUrl = resume.getOrDefault("variantUrl", "");
            audioUrl = resume.getOrDefault("audioUrl", "");
            doneSegments = Proto.stateInt(resume, "doneSegments", 0);
            audioDoneSegments = Proto.stateInt(resume, "audioDoneSegments", 0);
            doneBytes = Proto.stateLong(resume, "doneBytes", 0);
            audioDoneBytes = Proto.stateLong(resume, "audioDoneBytes", 0);
            lastSequence = Proto.stateLong(resume, "lastSequence", -1);
        }

        @Override public String state() {
            Map<String, String> s = new LinkedHashMap<>();
            s.put("kind", "hls");
            s.put("variantUrl", variantUrl);
            s.put("audioUrl", audioUrl);
            s.put("doneSegments", String.valueOf(doneSegments));
            s.put("audioDoneSegments", String.valueOf(audioDoneSegments));
            s.put("doneBytes", String.valueOf(doneBytes));
            s.put("audioDoneBytes", String.valueOf(audioDoneBytes));
            s.put("lastSequence", String.valueOf(lastSequence));
            s.put("live", live ? "1" : "0");
            return Proto.encodeState(s);
        }

        @Override protected void closeSinks() throws Exception {
            try { sink.close(); } finally {
                if (audioSink != null) audioSink.close();
            }
        }

        public boolean isLive() { return live; }

        @Override protected void run() throws Exception {
            String text = fetchText(url);
            String mediaUrl = url;
            if (isMaster(text)) {
                Master master = parseMaster(text, url);
                if (master.variants.isEmpty())
                    throw new IOException("master playlist has no variants");
                if (audioOnly) {
                    Rendition audio = null;
                    for (Rendition r : master.renditions)
                        if (r.type.equals("AUDIO") && r.uri != null
                                && (audio == null || r.isDefault)) audio = r;
                    if (audio != null) {
                        mediaUrl = audio.uri;
                        variantUrl = mediaUrl;
                    } else {
                        Variant v = null;
                        for (Variant cand : master.variants)
                            if (cand.audioOnly()) { v = cand; break; }
                        if (v == null) throw new IOException("no audio-only stream");
                        mediaUrl = v.url;
                        variantUrl = mediaUrl;
                    }
                } else {
                    int idx = variantIndex >= 0
                            && variantIndex < master.variants.size()
                            ? variantIndex
                            : chooseVariant(master.variants, maxHeight);
                    Variant v = master.variants.get(idx);
                    mediaUrl = v.url;
                    variantUrl = v.url;
                    Rendition audio = chooseAudio(master, v);
                    audioUrl = audio == null ? "" : audio.uri;
                }
                text = fetchText(mediaUrl);
            } else {
                variantUrl = url;
            }
            Media media = parseMedia(text, mediaUrl);
            live = !media.endList;
            events.onProbed(-1, true);
            activeConns = connections;
            // Truncate any partial segment write past the checkpoint.
            if (sink.length() > doneBytes) sink.setLength(doneBytes);
            downloadedBytes.set(doneBytes + audioDoneBytes);
            progress();

            if (!live) {
                downloadTrack(media, sink, false);
                if (!audioUrl.isEmpty() && audioSink != null) {
                    Media audio = parseMedia(fetchText(audioUrl), audioUrl);
                    downloadTrack(audio, audioSink, true);
                }
                sink.sync();
                if (audioSink != null) audioSink.sync();
                totalBytes = doneBytes + audioDoneBytes;
                downloadedBytes.set(totalBytes);
                progress();
                checkpoint();
                reportCompleted(totalBytes);
                return;
            }

            // Live: record new segments until ENDLIST or the user stops.
            // Stopping finalizes the recording as a completed download.
            String currentText = text;
            while (true) {
                Media current = parseMedia(currentText, mediaUrl);
                List<Segment> fresh = new ArrayList<>();
                for (Segment s : current.segments) {
                    if (s.init) {
                        if (doneSegments == 0) fresh.add(s);
                    } else if (s.sequence > lastSequence) {
                        fresh.add(s);
                    }
                }
                if (!fresh.isEmpty()) {
                    Media batch = new Media();
                    batch.segments = fresh;
                    batch.endList = current.endList;
                    downloadTrack(batch, sink, false, true);
                }
                if (current.endList) break;
                if (stopRequested()) break;
                double wait = current.targetDuration > 0
                        ? current.targetDuration / 2 : 2;
                sleepInterruptibly((long) (wait * 1000));
                if (stopRequested()) break;
                currentText = fetchText(mediaUrl);
            }
            sink.sync();
            totalBytes = doneBytes;
            downloadedBytes.set(doneBytes);
            progress();
            checkpoint();
            reportCompleted(totalBytes);
        }

        private void downloadTrack(Media media, Sink out, boolean audio)
                throws Exception {
            downloadTrack(media, out, audio, false);
        }

        private void downloadTrack(Media media, final Sink out,
                                   final boolean audio, boolean liveBatch)
                throws Exception {
            int from = liveBatch ? 0 : (audio ? audioDoneSegments : doneSegments);
            long offset = audio ? audioDoneBytes : doneBytes;
            if (out.length() > offset) out.setLength(offset);
            final List<Segment> segments = media.segments;
            final long[] lastCheckpoint = {System.currentTimeMillis()};
            final long[] lastProgress = {0};
            Proto.SegmentWindow.run(from, segments.size(), connections,
                    index -> fetchSegment(segments.get(index)),
                    out, offset,
                    (index, bytes) -> {
                        if (audio) {
                            audioDoneSegments = index + 1;
                            audioDoneBytes += bytes;
                        } else {
                            doneSegments = liveBatch
                                    ? doneSegments + 1 : index + 1;
                            doneBytes += bytes;
                            Segment s = segments.get(index);
                            if (!s.init) lastSequence = Math.max(lastSequence, s.sequence);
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


        private String fetchText(String u) throws IOException {
            Proto.FetchResult r = fetcher.open(u, null, -1, -1);
            if (r.code >= 400) {
                r.close();
                throw new IOException("HTTP " + r.code + " for " + u);
            }
            return r.readText();
        }

        byte[] fetchSegment(Segment s) throws Exception {
            long start = s.byteRangeOffset;
            long end = s.byteRangeLength >= 0 && start >= 0
                    ? start + s.byteRangeLength - 1 : -1;
            Proto.FetchResult r = fetcher.open(s.url, null,
                    s.byteRangeLength >= 0 ? Math.max(0, start) : -1, end);
            if (r.code >= 400) {
                r.close();
                throw new IOException("HTTP " + r.code + " for segment " + s.url);
            }
            byte[] data = r.readAll();
            // Server ignored the Range header: slice the wanted window.
            if (s.byteRangeLength >= 0 && r.code == 200
                    && data.length > s.byteRangeLength && start >= 0
                    && start < data.length) {
                data = Arrays.copyOfRange(data, (int) start,
                        (int) Math.min(data.length, start + s.byteRangeLength));
            }
            if (!throttle(Math.max(1, data.length)))
                throw new InterruptedException("paused");
            if (s.keyUrl != null) {
                byte[] key = key(s.keyUrl);
                byte[] iv = s.keyIv != null ? s.keyIv : ivForSequence(s.sequence);
                data = decryptAes128(data, key, iv);
            }
            return data;
        }

        private byte[] key(String keyUrl) throws IOException {
            synchronized (keyCache) {
                byte[] key = keyCache.get(keyUrl);
                if (key == null) {
                    Proto.FetchResult r = fetcher.open(keyUrl, null, -1, -1);
                    if (r.code >= 400) {
                        r.close();
                        throw new IOException("HTTP " + r.code + " for key");
                    }
                    key = r.readAll();
                    if (key.length != 16)
                        throw new IOException("AES-128 key is " + key.length
                                + " bytes, expected 16");
                    keyCache.put(keyUrl, key);
                }
                return key;
            }
        }
    }

    /** Probe for the add-URL quality picker. */
    public static final class Probe {
        public boolean master;
        public Master masterPlaylist;
        public Media mediaPlaylist;
        public boolean live, fmp4;
        public double durationSeconds;
    }

    public static Probe probe(Proto.Fetcher fetcher, String url) throws IOException {
        Proto.FetchResult r = fetcher.open(url, null, -1, -1);
        if (r.code >= 400) {
            r.close();
            throw new IOException("HTTP " + r.code);
        }
        String text = new String(r.readAll(), StandardCharsets.UTF_8);
        Probe p = new Probe();
        if (isMaster(text)) {
            p.master = true;
            p.masterPlaylist = parseMaster(text, r.finalUrl);
        } else {
            p.mediaPlaylist = parseMedia(text, r.finalUrl);
            p.live = !p.mediaPlaylist.endList;
            p.fmp4 = p.mediaPlaylist.fmp4;
            p.durationSeconds = p.mediaPlaylist.totalDuration();
        }
        return p;
    }
}
