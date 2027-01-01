package com.sepehr.prism.send;

import com.sepehr.prism.core.Json;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;

/**
 * The wire format: the open LocalSend protocol, version 2, as upstream
 * crates/prism-send/src/proto.rs speaks it, so phones and computers with
 * any compatible app (LocalSend, desktop Prism) can exchange files with
 * this one. Prism adds one optional field ({@code prism}) other apps
 * ignore; two Prisms use it to split big files over several connections
 * ({@code POST /api/prism/v1/upload-part}).
 *
 * Pure logic (JSON encode/decode, path safety, PIN gate, scan targets,
 * transfer state machine) — no Android, no sockets — so it is testable
 * in-process. The Android runtime (discovery, HTTPS server, client) is
 * {@link SendEngine}.
 */
public final class LocalSend {
    private LocalSend() {}

    public static final int DEFAULT_PORT = 53317;
    /** Default multicast group (224.0.0.0/24: some Android devices reject
     *  other groups). */
    public static final String MULTICAST_GROUP = "224.0.0.167";
    public static final String PROTOCOL_VERSION = "2.1";
    /** Shown under the name on other devices (upstream DEVICE_MODEL). */
    public static final String DEVICE_MODEL = "Prism";
    public static final int PRISM_EXTENSION = 1;
    public static final String API = "/api/localsend/v2";
    /** Files at least this big go over several connections to a Prism. */
    public static final long PARTS_FROM = 32L << 20;
    public static final int PARTS = 4;
    public static final int MAX_FILES = 50_000;
    /** How long an incoming request waits for the user (upstream). */
    public static final long DECIDE_TIMEOUT_MS = 5L * 60 * 1000;
    /** Devices not heard from for this long leave the list (upstream). */
    public static final long FORGET_AFTER_MS = 75_000;

    // ------------------------------------------------------------- devices
    /** A device as it introduces itself (multicast, /register, prepare info). */
    public static final class DeviceInfo {
        public String alias = "";
        public String version = "1.0";
        public String deviceModel;          // null when absent
        public String deviceType;           // mobile|desktop|web|headless|server|other
        /** SHA-256 of the HTTPS certificate (upper-case hex), or a random
         *  string over plain HTTP. */
        public String fingerprint = "";
        public Integer port;
        public String protocol;             // http|https
        public boolean download;
        public Boolean announce;            // multicast: true asks for answers
        public Boolean announcement;        // protocol v1 name of announce
        public Integer prismVersion;        // null = not a Prism
        public boolean prismParts;

        public boolean wantsAnswer() {
            if (announce != null) return announce;
            if (announcement != null) return announcement;
            return false;
        }
        public boolean isPrism() {
            return prismVersion != null && prismVersion >= 1;
        }
        public boolean https() {
            return protocol == null || protocol.equals("https");
        }
    }

    public static Map<String, Object> deviceInfoJson(DeviceInfo d,
                                                     boolean withPortProtocol) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("alias", d.alias);
        m.put("version", d.version);
        m.put("deviceModel", d.deviceModel);
        m.put("deviceType", d.deviceType);
        m.put("fingerprint", d.fingerprint);
        if (withPortProtocol) {
            if (d.port != null) m.put("port", d.port);
            if (d.protocol != null) m.put("protocol", d.protocol);
        }
        m.put("download", d.download);
        if (d.announce != null) m.put("announce", d.announce);
        if (d.announcement != null) m.put("announcement", d.announcement);
        if (d.prismVersion != null) {
            Map<String, Object> p = new LinkedHashMap<>();
            p.put("version", d.prismVersion);
            p.put("parts", d.prismParts);
            m.put("prism", p);
        }
        return m;
    }

    public static String encodeDeviceInfo(DeviceInfo d, boolean withPortProtocol) {
        return Json.write(deviceInfoJson(d, withPortProtocol));
    }

    /** Tolerant decode: old apps, unknown device types, nulls (upstream). */
    public static DeviceInfo parseDeviceInfo(String json) {
        return deviceInfoFrom(Json.parseObject(json));
    }

    public static DeviceInfo deviceInfoFrom(Map<String, Object> m) {
        if (m == null) throw new IllegalArgumentException("not an object");
        DeviceInfo d = new DeviceInfo();
        d.alias = Json.str(m, "alias", "");
        d.version = Json.str(m, "version", "1.0");
        d.deviceModel = Json.str(m, "deviceModel", null);
        String type = Json.str(m, "deviceType", null);
        if (type != null && !DEVICE_TYPES.contains(type)) type = "other";
        d.deviceType = type;
        d.fingerprint = Json.str(m, "fingerprint", "");
        Object port = m.get("port");
        d.port = port instanceof Number ? ((Number) port).intValue() : null;
        String proto = Json.str(m, "protocol", null);
        d.protocol = "http".equals(proto) ? "http"
                : "https".equals(proto) ? "https" : null;
        d.download = Json.bool(m, "download", false);
        Object ann = m.get("announce");
        d.announce = ann instanceof Boolean ? (Boolean) ann : null;
        Object ann1 = m.get("announcement");
        d.announcement = ann1 instanceof Boolean ? (Boolean) ann1 : null;
        Map<String, Object> prism = Json.obj(m.get("prism"));
        if (prism != null) {
            d.prismVersion = (int) Json.num(prism, "version", 0);
            d.prismParts = Json.bool(prism, "parts", false);
        }
        return d;
    }

    /** Our own introduction (upstream our_info; deviceType mobile here). */
    public static DeviceInfo ourInfo(String alias, String fingerprint, int port,
                                     boolean https, Boolean announce) {
        DeviceInfo d = new DeviceInfo();
        d.alias = alias;
        d.version = PROTOCOL_VERSION;
        d.deviceModel = DEVICE_MODEL;
        d.deviceType = "mobile";
        d.fingerprint = fingerprint;
        d.port = port;
        d.protocol = https ? "https" : "http";
        d.download = false;
        d.announce = announce;
        d.announcement = announce;
        d.prismVersion = PRISM_EXTENSION;
        d.prismParts = true;
        return d;
    }

    // --------------------------------------------------------------- files
    public static final class FileDto {
        public String id, fileName, fileType;
        public long size;
        public String sha256, preview;
        public String modified;             // ISO-8601, optional

        public boolean isText() {
            return fileType != null && (fileType.equals("text")
                    || fileType.startsWith("text/"));
        }
    }

    public static Map<String, Object> fileDtoJson(FileDto f) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", f.id);
        m.put("fileName", f.fileName);
        m.put("size", f.size);
        m.put("fileType", f.fileType);
        // Nulls the other apps expect (upstream writes them too).
        m.put("sha256", f.sha256);
        m.put("preview", f.preview);
        if (f.modified != null) {
            Map<String, Object> meta = new LinkedHashMap<>();
            meta.put("modified", f.modified);
            meta.put("accessed", null);
            m.put("metadata", meta);
        } else m.put("metadata", null);
        return m;
    }

    public static FileDto fileDtoFrom(Map<String, Object> m) {
        FileDto f = new FileDto();
        f.id = Json.str(m, "id", "");
        f.fileName = Json.str(m, "fileName", "");
        f.size = Json.num(m, "size", 0);
        f.fileType = Json.str(m, "fileType", "application/octet-stream");
        f.sha256 = Json.str(m, "sha256", null);
        f.preview = Json.str(m, "preview", null);
        Map<String, Object> meta = Json.obj(m.get("metadata"));
        if (meta != null) f.modified = Json.str(meta, "modified", null);
        return f;
    }

    public static final class PrepareRequest {
        public DeviceInfo info;
        public LinkedHashMap<String, FileDto> files = new LinkedHashMap<>();

        /** A single text with its content in preview: a message, no
         *  transfer needed (upstream message()). */
        public String message() {
            if (files.size() != 1) return null;
            FileDto f = files.values().iterator().next();
            if (f.preview == null || !f.isText()) return null;
            long bytes = f.preview.getBytes(StandardCharsets.UTF_8).length;
            return bytes >= f.size ? f.preview : null;
        }
        public long totalSize() {
            long t = 0;
            for (FileDto f : files.values()) t += Math.max(0, f.size);
            return t;
        }
    }

    public static String encodePrepare(PrepareRequest r) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("info", deviceInfoJson(r.info, true));
        Map<String, Object> files = new LinkedHashMap<>();
        for (Map.Entry<String, FileDto> e : r.files.entrySet())
            files.put(e.getKey(), fileDtoJson(e.getValue()));
        m.put("files", files);
        return Json.write(m);
    }

    public static PrepareRequest parsePrepare(String json) {
        Map<String, Object> m = Json.parseObject(json);
        PrepareRequest r = new PrepareRequest();
        r.info = deviceInfoFrom(Json.obj(m.get("info")));
        Map<String, Object> files = Json.obj(m.get("files"));
        if (files != null)
            for (Map.Entry<String, Object> e : files.entrySet()) {
                Map<String, Object> fm = Json.obj(e.getValue());
                if (fm == null) continue;
                FileDto f = fileDtoFrom(fm);
                if (f.id.isEmpty()) f.id = e.getKey();
                r.files.put(e.getKey(), f);
            }
        return r;
    }

    public static final class PrepareResponse {
        public String sessionId;
        public LinkedHashMap<String, String> files = new LinkedHashMap<>();
    }

    public static String encodePrepareResponse(PrepareResponse r) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("sessionId", r.sessionId);
        m.put("files", new LinkedHashMap<>(r.files));
        return Json.write(m);
    }

    public static PrepareResponse parsePrepareResponse(String json) {
        Map<String, Object> m = Json.parseObject(json);
        PrepareResponse r = new PrepareResponse();
        r.sessionId = Json.str(m, "sessionId", "");
        Map<String, Object> files = Json.obj(m.get("files"));
        if (files != null)
            for (Map.Entry<String, Object> e : files.entrySet())
                if (e.getValue() instanceof String)
                    r.files.put(e.getKey(), (String) e.getValue());
        return r;
    }

    /** Status message body other apps read (upstream status()). */
    public static String statusJson(String message) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("message", message);
        return Json.write(m);
    }

    // ------------------------------------------------------------ PIN gate
    /**
     * Receiver PIN check with the upstream lockout: 5 wrong PINs from one
     * address inside a minute answer 429; a missing PIN answers 401
     * without counting (the sender is then asked for one).
     */
    public static final class PinGate {
        public enum Result { OK, REQUIRED, TOO_MANY }
        private final Map<String, long[]> failures = new HashMap<>(); // ip -> {count, sinceMs}

        public synchronized Result check(String configuredPin, String given,
                                         String ip, long nowMs) {
            if (configuredPin == null || configuredPin.isEmpty()) return Result.OK;
            if (failures.size() > 64) {
                failures.values().removeIf(v -> nowMs - v[1] > 60_000);
            }
            long[] entry = failures.get(ip);
            if (entry == null || nowMs - entry[1] > 60_000) {
                entry = new long[]{0, nowMs};
                failures.put(ip, entry);
            }
            if (entry[0] >= 5) return Result.TOO_MANY;
            if (!configuredPin.equals(given)) {
                if (given != null) entry[0]++;
                return Result.REQUIRED;
            }
            failures.remove(ip);
            return Result.OK;
        }
    }

    /** PIN as it may be set (upstream: at most 32 characters). */
    public static String cleanPin(String pin) {
        if (pin == null) return "";
        String p = pin.trim();
        return p.length() > 32 ? null : p;
    }

    // --------------------------------------------------------- path safety
    private static final Set<String> RESERVED_NAMES = new HashSet<>(Arrays.asList(
            "con", "prn", "aux", "nul", "com1", "com2", "com3", "com4", "com5",
            "com6", "com7", "com8", "com9", "lpt1", "lpt2", "lpt3", "lpt4",
            "lpt5", "lpt6", "lpt7", "lpt8", "lpt9"));

    /**
     * One path component made safe on every system (upstream
     * fsutil::safe_component): no separators/control characters, nothing
     * Windows forbids, no trailing dots/spaces, not empty, at most
     * 200 bytes keeping the extension.
     */
    public static String safeComponent(String name) {
        if (name == null) return null;
        StringBuilder cleaned = new StringBuilder();
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            if ("<>:\"/\\|?*".indexOf(c) >= 0 || c < 0x20 || c == 0x7f)
                cleaned.append('_');
            else cleaned.append(c);
        }
        String trimmed = cleaned.toString().trim();
        while (trimmed.endsWith(".") || trimmed.endsWith(" "))
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        if (trimmed.isEmpty() || trimmed.equals(".") || trimmed.equals(".."))
            return null;
        String stem = trimmed.split("\\.", 2)[0].toLowerCase(Locale.ROOT);
        String out = RESERVED_NAMES.contains(stem) ? "_" + trimmed : trimmed;
        if (out.getBytes(StandardCharsets.UTF_8).length > 200) {
            String ext = null;
            int dot = out.lastIndexOf('.');
            if (dot > 0) {
                String e = out.substring(dot + 1);
                if (e.length() < 16) ext = e;
            }
            int keepBytes = ext == null ? 200 : 200 - ext.length() - 1;
            StringBuilder b = new StringBuilder();
            int bytes = 0;
            for (int i = 0; i < out.length();) {
                int cp = out.codePointAt(i);
                int len = new String(Character.toChars(cp))
                        .getBytes(StandardCharsets.UTF_8).length;
                if (bytes + len > keepBytes) break;
                b.appendCodePoint(cp);
                bytes += len;
                i += Character.charCount(cp);
            }
            out = ext == null ? b.toString() : b + "." + ext;
        }
        return out;
    }

    /**
     * The relative path a sender gave ("Folder/sub/file.txt"), made safe.
     * Null when nothing usable is left or it tries to leave the folder
     * (absolute paths, "..", drive letters). Upstream safe_relative.
     */
    public static String safeRelative(String name) {
        if (name == null) return null;
        String normalized = name.replace('\\', '/');
        if (normalized.startsWith("/") || normalized.contains(":/")
                || (normalized.length() > 1 && normalized.charAt(1) == ':'))
            return null;
        StringBuilder out = new StringBuilder();
        int depth = 0;
        for (String part : normalized.split("/")) {
            if (part.isEmpty() || part.equals(".")) continue;
            if (part.equals("..")) return null;
            String safe = safeComponent(part);
            if (safe == null) return null;
            if (out.length() > 0) out.append('/');
            out.append(safe);
            if (++depth > 32) return null;
        }
        return out.length() == 0 ? null : out.toString();
    }

    /** Fallback name when safeRelative rejects: last component, else a
     *  generated one (upstream prepare-upload). */
    public static String fallbackName(String fileName, String fileId) {
        String last = fileName == null ? "" : fileName;
        int slash = Math.max(last.lastIndexOf('/'), last.lastIndexOf('\\'));
        if (slash >= 0) last = last.substring(slash + 1);
        String safe = safeComponent(last);
        if (safe != null) return safe;
        String id = fileId == null ? "" : fileId;
        return "file-" + id.substring(0, Math.min(8, id.length()));
    }

    /** "name", or "name (1).ext", "(2)"… when taken (upstream unique_path,
     *  with the existence check supplied by the storage layer). */
    public static String uniqueName(String name,
                                    java.util.function.Predicate<String> taken) {
        if (!taken.test(name)) return name;
        int dot = name.lastIndexOf('.');
        String stem = dot > 0 ? name.substring(0, dot) : name;
        String ext = dot > 0 ? name.substring(dot) : "";
        if (stem.isEmpty()) { stem = name; ext = ""; }
        for (int n = 1; n < 10_000; n++) {
            String candidate = stem + " (" + n + ")" + ext;
            if (!taken.test(candidate)) return candidate;
        }
        return stem + " (" + UUID.randomUUID().toString().replace("-", "")
                + ")" + ext;
    }

    // ------------------------------------------------------------- identity
    /** Upper-case hex SHA-256 of a certificate (DER): the fingerprint. */
    public static String fingerprint(byte[] certDer) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(certDer);
            StringBuilder b = new StringBuilder(64);
            for (byte by : digest)
                b.append(String.format(Locale.ROOT, "%02X", by & 0xff));
            return b.toString();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    public static boolean isFingerprint(String s) {
        if (s == null || s.length() != 64) return false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (!((c >= '0' && c <= '9') || (c >= 'A' && c <= 'F'))) return false;
        }
        return true;
    }

    // ---------------------------------------------------------------- names
    /** Ready-made device names: a colour and a beam (upstream names.rs). */
    public static final String[][] PRESETS = {
            {"Pink Beam", "#ec4899"}, {"White Beam", "#e5e7eb"},
            {"Blue Beam", "#3b82f6"}, {"Violet Beam", "#8b5cf6"},
            {"Green Beam", "#22c55e"}, {"Amber Beam", "#f59e0b"},
            {"Coral Beam", "#fb7185"}, {"Teal Beam", "#14b8a6"},
            {"Gold Beam", "#eab308"}, {"Silver Beam", "#94a3b8"},
            {"Ruby Beam", "#e11d48"}, {"Indigo Beam", "#6366f1"},
            {"Cyan Beam", "#06b6d4"}, {"Lime Beam", "#84cc16"},
            {"Orange Beam", "#f97316"}, {"Red Beam", "#ef4444"},
            {"Mint Beam", "#34d399"}, {"Lilac Beam", "#c084fc"},
            {"Rose Beam", "#f43f5e"}, {"Azure Beam", "#0ea5e9"}};

    public static String randomName(Random random) {
        return PRESETS[random.nextInt(PRESETS.length)][0];
    }

    /** A device name as it may be shown/sent: trimmed, single-line,
     *  at most 48 characters (upstream clean_alias). */
    public static String cleanAlias(String alias) {
        if (alias == null) return "";
        StringBuilder oneLine = new StringBuilder();
        for (int i = 0; i < alias.length(); i++) {
            char c = alias.charAt(i);
            oneLine.append(c < 0x20 || c == 0x7f ? ' ' : c);
        }
        String joined = oneLine.toString().trim().replaceAll("\\s+", " ");
        return joined.length() > 48 ? joined.substring(0, 48) : joined;
    }

    /** Colour of a device's badge (upstream beamColor). */
    public static String beamColor(String alias) {
        if (alias != null)
            for (String[] p : PRESETS)
                if (p[0].equalsIgnoreCase(alias.trim())) return p[1];
        String[] spectrum = {"#8b7bff", "#6a8cff", "#46a8ff", "#2fcbe6",
                "#2ed3a9", "#7ad66a", "#f2c14e", "#ff7f8f"};
        long h = 0;
        if (alias != null)
            for (int i = 0; i < alias.length(); i++)
                h = (h * 31 + alias.charAt(i)) & 0xffffffffL;
        return spectrum[(int) (h % spectrum.length)];
    }

    // -------------------------------------------------------------- network
    /** "192.168.1.20" or "192.168.1.20:53317" (upstream parse_address);
     *  returns {ip, port} or null. IPv4 only, like discovery. */
    public static String[] parseAddress(String s) {
        if (s == null) return null;
        String v = s.trim();
        if (v.startsWith("https://")) v = v.substring(8);
        else if (v.startsWith("http://")) v = v.substring(7);
        while (v.endsWith("/")) v = v.substring(0, v.length() - 1);
        String ip = v;
        int port = DEFAULT_PORT;
        int colon = v.lastIndexOf(':');
        if (colon > 0) {
            try {
                port = Integer.parseInt(v.substring(colon + 1));
                ip = v.substring(0, colon);
            } catch (NumberFormatException e) { return null; }
        }
        if (port < 1 || port > 65535 || !isIpv4(ip)) return null;
        return new String[]{ip, String.valueOf(port)};
    }

    public static boolean isIpv4(String ip) {
        if (ip == null) return false;
        String[] parts = ip.split("\\.", -1);
        if (parts.length != 4) return false;
        for (String p : parts) {
            if (p.isEmpty() || p.length() > 3) return false;
            for (int i = 0; i < p.length(); i++)
                if (!Character.isDigit(p.charAt(i))) return false;
            if (Integer.parseInt(p) > 255) return false;
        }
        return true;
    }

    public static long ipv4ToLong(String ip) {
        long v = 0;
        for (String p : ip.split("\\.")) v = (v << 8) | Integer.parseInt(p);
        return v;
    }

    public static String longToIpv4(long v) {
        return ((v >> 24) & 255) + "." + ((v >> 16) & 255) + "."
                + ((v >> 8) & 255) + "." + (v & 255);
    }

    /**
     * Every other address of the own network, for the scan fallback when
     * announcements are blocked (upstream net::neighbours): host addresses
     * of the prefix, capped so a huge prefix cannot flood the LAN.
     */
    public static List<String> neighbours(String ip, int prefix) {
        List<String> out = new ArrayList<>();
        if (!isIpv4(ip)) return out;
        int p = Math.max(16, Math.min(30, prefix));
        long addr = ipv4ToLong(ip);
        long mask = (0xffffffffL << (32 - p)) & 0xffffffffL;
        long network = addr & mask;
        long broadcast = network | (~mask & 0xffffffffL);
        for (long host = network + 1; host < broadcast; host++) {
            if (host == addr) continue;
            out.add(longToIpv4(host));
            if (out.size() >= 1022) break;
        }
        return out;
    }

    /** Whether an interface address is worth announcing/scanning on. */
    public static boolean usableAddress(String ip) {
        if (!isIpv4(ip)) return false;
        long v = ipv4ToLong(ip);
        if ((v >> 24) == 127) return false;              // loopback
        if ((v >> 16) == 0xa9fe) return false;           // 169.254 link-local
        if (v == 0) return false;
        if ((v >> 28) == 0xe) return false;              // multicast
        return true;
    }

    // --------------------------------------------------------- state machine
    /**
     * Transfer lifecycle (upstream TransferState), with the transitions the
     * send/receive flows may take. Illegal transitions are refused so a
     * late network answer cannot resurrect a finished transfer.
     */
    public enum State {
        PREPARING, WAITING, NEED_PIN, SENDING,
        DONE, PARTIAL, DECLINED, BUSY, FAILED, CANCELLED;

        public boolean isOver() {
            return this == DONE || this == PARTIAL || this == DECLINED
                    || this == BUSY || this == FAILED || this == CANCELLED;
        }
        public boolean isActive() { return !isOver(); }

        public boolean canGoTo(State next) {
            if (isOver()) return false;
            if (next == CANCELLED || next == FAILED) return true;
            switch (this) {
                case PREPARING:
                    return next == WAITING || next == SENDING || next == DONE;
                case WAITING:
                    return next == NEED_PIN || next == SENDING || next == DONE
                            || next == DECLINED || next == BUSY;
                case NEED_PIN:
                    return next == WAITING || next == SENDING || next == DONE
                            || next == DECLINED || next == BUSY;
                case SENDING:
                    return next == DONE || next == PARTIAL;
                default:
                    return false;
            }
        }
    }

    /** Upload-part ranges for a big file to another Prism (upstream:
     *  4 parts, 1 MiB aligned). Each entry is {offset, length}. */
    public static List<long[]> partRanges(long size) {
        List<long[]> out = new ArrayList<>();
        if (size <= 0) return out;
        long step = (size + PARTS - 1) / PARTS;
        step = ((step + (1 << 20) - 1) / (1 << 20)) << 20;
        for (long s = 0; s < size; s += step)
            out.add(new long[]{s, Math.min(step, size - s)});
        return out;
    }

    /** Whether ranges cover [0,size) exactly once (receive-side check). */
    public static boolean rangesComplete(List<long[]> ranges, long size) {
        if (size == 0) return true;
        List<long[]> sorted = new ArrayList<>(ranges);
        Collections.sort(sorted, new Comparator<long[]>() {
            @Override public int compare(long[] a, long[] b) {
                return Long.compare(a[0], b[0]);
            }
        });
        long at = 0;
        for (long[] r : sorted) {
            if (r[0] != at || r[1] <= 0) return false;
            at += r[1];
        }
        return at == size;
    }

    public static boolean rangesOverlap(List<long[]> ranges, long start, long end) {
        for (long[] r : ranges)
            if (start < r[0] + r[1] && r[0] < end) return true;
        return false;
    }

    private static final Set<String> DEVICE_TYPES = Collections.unmodifiableSet(
            new HashSet<>(Arrays.asList("mobile", "desktop", "web", "headless", "server")));
    private static final java.util.regex.Pattern URL_PATTERN =
            java.util.regex.Pattern.compile("https?://[^\\s<>\"']+",
                    java.util.regex.Pattern.CASE_INSENSITIVE);
    private static final java.util.regex.Pattern TRAILING_PUNCT =
            java.util.regex.Pattern.compile("[),.;:!?]+$");

    /** First link in a received text (upstream firstUrl). */
    public static String firstUrl(String text) {
        if (text == null) return null;
        java.util.regex.Matcher m = URL_PATTERN.matcher(text);
        if (!m.find()) return null;
        return TRAILING_PUNCT.matcher(m.group()).replaceAll("");
    }
}
