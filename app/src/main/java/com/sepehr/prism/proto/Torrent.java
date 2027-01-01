package com.sepehr.prism.proto;

import java.io.IOException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;

/**
 * BitTorrent metainfo (.torrent) and magnet URIs.
 *
 * v1 torrents are fully supported. Hybrid v1+v2 torrents download through
 * their v1 piece layer (the v1 info-hash is what trackers/peers use).
 * v2-only torrents (BEP 52, "meta version": 2 with a file tree and no v1
 * pieces) are parsed for display — name, file list, sizes — but cannot be
 * downloaded yet; the engine fails them with a clear message instead of
 * pretending. See docs/FIDELITY.md.
 */
public final class Torrent {
    private Torrent() {}

    public static final class FileEntry {
        public String path;        // relative, "/" separated, sanitized
        public long length;
        public long offset;        // offset in the concatenated stream
        public int index;
    }

    public static final class Meta {
        public String name = "";
        public byte[] infoHash;            // v1 SHA-1 (null for v2-only)
        public byte[] infoHashV2;          // truncated SHA-256, when present
        public byte[] infoRaw;             // raw info dict bytes
        public long pieceLength;
        public List<byte[]> pieceHashes = new ArrayList<>(); // 20 bytes each
        public List<FileEntry> files = new ArrayList<>();
        public long totalSize;
        public List<List<String>> trackerTiers = new ArrayList<>();
        public boolean isPrivate;
        public int metaVersion = 1;
        public boolean v2Only;
        public String comment = "", createdBy = "";
        public List<String> webSeeds = new ArrayList<>();

        public int pieceCount() { return pieceHashes.size(); }
        public long pieceSize(int piece) {
            long start = piece * pieceLength;
            return Math.min(pieceLength, totalSize - start);
        }
        public String infoHashHex() {
            return infoHash == null ? "" : Proto.hex(infoHash);
        }
        public List<String> trackers() {
            List<String> out = new ArrayList<>();
            for (List<String> tier : trackerTiers)
                for (String t : tier) if (!out.contains(t)) out.add(t);
            return out;
        }
    }

    public static Meta parse(byte[] torrentBytes) throws IOException {
        Bencode.Decoded decoded = Bencode.decodeFull(torrentBytes);
        Map<String, Object> root = Bencode.dict(decoded.value);
        if (root == null) throw new IOException("not a torrent file");
        Map<String, Object> info = Bencode.dict(root.get("info"));
        if (info == null || decoded.infoRaw == null)
            throw new IOException("torrent has no info dictionary");
        Meta m = parseInfo(info, decoded.infoRaw);
        String announce = Bencode.str(root, "announce");
        List<Object> tiers = Bencode.list(root.get("announce-list"));
        if (tiers != null) {
            for (Object tierObj : tiers) {
                List<Object> tier = Bencode.list(tierObj);
                List<String> urls = new ArrayList<>();
                if (tier != null) {
                    for (Object u : tier) {
                        if (u instanceof byte[])
                            urls.add(new String((byte[]) u, StandardCharsets.UTF_8));
                    }
                } else if (tierObj instanceof byte[]) {
                    urls.add(new String((byte[]) tierObj, StandardCharsets.UTF_8));
                }
                if (!urls.isEmpty()) m.trackerTiers.add(urls);
            }
        }
        if (announce != null && !announce.isEmpty()) {
            boolean seen = false;
            for (List<String> tier : m.trackerTiers) if (tier.contains(announce)) seen = true;
            if (!seen) m.trackerTiers.add(0, new ArrayList<>(Arrays.asList(announce)));
        }
        String comment = Bencode.str(root, "comment");
        if (comment != null) m.comment = comment;
        String by = Bencode.str(root, "created by");
        if (by != null) m.createdBy = by;
        List<Object> urlList = Bencode.list(root.get("url-list"));
        if (urlList != null) for (Object u : urlList)
            if (u instanceof byte[])
                m.webSeeds.add(new String((byte[]) u, StandardCharsets.UTF_8));
        String singleSeed = Bencode.str(root, "url-list");
        if (singleSeed != null) m.webSeeds.add(singleSeed);
        return m;
    }

    /** Parse just the info dictionary (magnet metadata exchange, BEP 9). */
    public static Meta parseInfo(byte[] infoRaw) throws IOException {
        Object v = Bencode.decode(infoRaw);
        Map<String, Object> info = Bencode.dict(v);
        if (info == null) throw new IOException("metadata is not a dictionary");
        return parseInfo(info, infoRaw);
    }

    private static Meta parseInfo(Map<String, Object> info, byte[] infoRaw)
            throws IOException {
        Meta m = new Meta();
        m.infoRaw = infoRaw;
        m.metaVersion = (int) Bencode.num(info, "meta version", 1);
        m.isPrivate = Bencode.num(info, "private", 0) != 0;
        String name = Bencode.str(info, "name");
        if (name == null) name = Bencode.str(info, "name.utf-8");
        m.name = sanitizePath(name == null ? "torrent" : name);
        m.pieceLength = Bencode.num(info, "piece length", 0);

        byte[] pieces = Bencode.bytes(info, "pieces");
        boolean hasV1 = pieces != null && m.pieceLength > 0;
        Map<String, Object> fileTree = Bencode.dict(info.get("file tree"));
        if (hasV1) {
            m.infoHash = sha1(infoRaw);
            if (pieces.length % 20 != 0)
                throw new IOException("piece hashes are not a multiple of 20");
            for (int i = 0; i < pieces.length; i += 20)
                m.pieceHashes.add(Arrays.copyOfRange(pieces, i, i + 20));
        }
        if (m.metaVersion >= 2 || fileTree != null) {
            try {
                MessageDigest md = MessageDigest.getInstance("SHA-256");
                m.infoHashV2 = Arrays.copyOf(md.digest(infoRaw), 20);
            } catch (Exception ignored) {}
        }
        m.v2Only = !hasV1;

        List<Object> files = Bencode.list(info.get("files"));
        long offset = 0;
        if (files != null) {
            for (Object fo : files) {
                Map<String, Object> f = Bencode.dict(fo);
                if (f == null) continue;
                FileEntry e = new FileEntry();
                e.length = Bencode.num(f, "length", 0);
                if (e.length < 0) throw new IOException("negative file length in torrent");
                List<Object> pathParts = Bencode.list(f.get("path.utf-8"));
                if (pathParts == null) pathParts = Bencode.list(f.get("path"));
                StringBuilder p = new StringBuilder();
                if (pathParts != null) for (Object part : pathParts) {
                    if (!(part instanceof byte[])) continue;
                    if (p.length() > 0) p.append('/');
                    p.append(new String((byte[]) part, StandardCharsets.UTF_8));
                }
                e.path = sanitizePath(p.toString());
                e.offset = offset;
                e.index = m.files.size();
                offset += e.length;
                m.files.add(e);
            }
        } else if (fileTree != null) {
            collectFileTree(fileTree, "", m);
            for (FileEntry e : m.files) {
                if (e.length < 0) throw new IOException("negative file length in torrent");
                e.offset = offset;
                offset += e.length;
            }
        } else {
            FileEntry e = new FileEntry();
            e.path = m.name;
            e.length = Bencode.num(info, "length", 0);
            if (e.length < 0) throw new IOException("negative file length in torrent");
            e.offset = 0;
            e.index = 0;
            m.files.add(e);
            offset = e.length;
        }
        m.totalSize = offset;
        if (!m.v2Only) {
            long expected = m.pieceLength > 0
                    ? (m.totalSize + m.pieceLength - 1) / m.pieceLength : 0;
            if (expected != m.pieceHashes.size())
                throw new IOException("piece count mismatch: " + m.pieceHashes.size()
                        + " hashes for " + expected + " pieces");
        }
        return m;
    }

    private static void collectFileTree(Map<String, Object> tree, String prefix,
                                        Meta m) {
        List<String> keys = new ArrayList<>(tree.keySet());
        Collections.sort(keys);
        for (String key : keys) {
            Map<String, Object> node = Bencode.dict(tree.get(key));
            if (node == null) continue;
            if (key.isEmpty()) {
                FileEntry e = new FileEntry();
                e.path = sanitizePath(prefix);
                e.length = Bencode.num(node, "length", 0);
                e.index = m.files.size();
                m.files.add(e);
            } else {
                collectFileTree(node, prefix.isEmpty() ? key : prefix + "/" + key, m);
            }
        }
    }

    /** Strip path traversal and characters Android filesystems reject. */
    public static String sanitizePath(String path) {
        if (path == null) return "file";
        String[] parts = path.replace('\\', '/').split("/");
        StringBuilder out = new StringBuilder();
        for (String part : parts) {
            String p = part.trim().replaceAll("[\\x00-\\x1f:*?\"<>|]", "_");
            if (p.isEmpty() || p.equals(".") || p.equals("..")) continue;
            if (out.length() > 0) out.append('/');
            out.append(p);
        }
        return out.length() == 0 ? "file" : out.toString();
    }

    public static byte[] sha1(byte[] data) {
        try { return MessageDigest.getInstance("SHA-1").digest(data); }
        catch (Exception e) { throw new IllegalStateException(e); }
    }

    // ------------------------------------------------------------ magnet
    public static final class Magnet {
        public byte[] infoHash;       // v1, 20 bytes
        public byte[] infoHashV2;     // from urn:btmh, truncated to 20
        public String name = "";
        public long exactLength = -1;
        public List<String> trackers = new ArrayList<>();
        public List<String> peers = new ArrayList<>(); // x.pe host:port
        public String original = "";
    }

    public static Magnet parseMagnet(String uri) throws IOException {
        if (uri == null || !uri.toLowerCase(Locale.ROOT).startsWith("magnet:"))
            throw new IOException("not a magnet link");
        Magnet m = new Magnet();
        m.original = uri.trim();
        String query = uri.substring(uri.indexOf('?') + 1);
        for (String pair : query.split("&")) {
            int eq = pair.indexOf('=');
            if (eq <= 0) continue;
            String key = pair.substring(0, eq).toLowerCase(Locale.ROOT);
            String value;
            try {
                value = URLDecoder.decode(pair.substring(eq + 1), "UTF-8");
            } catch (IllegalArgumentException e) {
                throw new IOException("bad percent-encoding in magnet link", e);
            }
            switch (key) {
                case "xt":
                    String v = value.toLowerCase(Locale.ROOT);
                    if (v.startsWith("urn:btih:")) {
                        String hash = value.substring("urn:btih:".length()).trim();
                        try {
                            m.infoHash = hash.length() == 40 ? Proto.unhex(hash)
                                    : base32Decode(hash);
                        } catch (IllegalArgumentException e) {
                            throw new IOException("bad info-hash in magnet link", e);
                        }
                        if (m.infoHash.length != 20)
                            throw new IOException("bad info-hash in magnet link");
                    } else if (v.startsWith("urn:btmh:")) {
                        // multihash: 0x12 0x20 + SHA-256 (hex)
                        try {
                            byte[] mh = Proto.unhex(value.substring("urn:btmh:".length()).trim());
                            if (mh.length >= 22)
                                m.infoHashV2 = Arrays.copyOfRange(mh, 2, 22);
                        } catch (IllegalArgumentException e) {
                            throw new IOException("bad v2 info-hash in magnet link", e);
                        }
                    }
                    break;
                case "dn": m.name = value; break;
                case "xl":
                    try { m.exactLength = Long.parseLong(value); }
                    catch (Exception ignored) {}
                    break;
                case "tr":
                    if (!m.trackers.contains(value)) m.trackers.add(value);
                    break;
                case "x.pe": m.peers.add(value); break;
                default: break;
            }
        }
        if (m.infoHash == null && m.infoHashV2 == null)
            throw new IOException("magnet link has no info-hash");
        return m;
    }

    public static byte[] base32Decode(String s) throws IOException {
        String alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567";
        String t = s.trim().toUpperCase(Locale.ROOT).replace("=", "");
        ByteArrayOutputStreamShim out = new ByteArrayOutputStreamShim();
        int buffer = 0, bits = 0;
        for (int i = 0; i < t.length(); i++) {
            int v = alphabet.indexOf(t.charAt(i));
            if (v < 0) throw new IOException("bad base32 in magnet link");
            buffer = (buffer << 5) | v;
            bits += 5;
            if (bits >= 8) {
                out.write((buffer >> (bits - 8)) & 0xff);
                bits -= 8;
            }
        }
        return out.toByteArray();
    }

    private static final class ByteArrayOutputStreamShim
            extends java.io.ByteArrayOutputStream {}

    // ------------------------------------------------------------ bitfield
    public static byte[] newBitfield(int pieces) {
        return new byte[(pieces + 7) / 8];
    }
    public static boolean hasPiece(byte[] bitfield, int piece) {
        if (piece < 0) return false;
        int i = piece / 8;
        return i < bitfield.length
                && (bitfield[i] & (0x80 >> (piece % 8))) != 0;
    }
    public static void setPiece(byte[] bitfield, int piece) {
        if (piece < 0) return;
        int i = piece / 8;
        if (i < bitfield.length) bitfield[i] |= (byte) (0x80 >> (piece % 8));
    }
    public static void clearPiece(byte[] bitfield, int piece) {
        if (piece < 0) return;
        int i = piece / 8;
        if (i < bitfield.length) bitfield[i] &= (byte) ~(0x80 >> (piece % 8));
    }
    public static int countPieces(byte[] bitfield, int pieces) {
        int n = 0;
        for (int i = 0; i < pieces; i++) if (hasPiece(bitfield, i)) n++;
        return n;
    }

    // ------------------------------------------------------------ picker
    /**
     * Rarest-first piece picker with file priorities and endgame.
     * Priority 0 = skip (file not selected), 1 = normal, 2 = high.
     * A piece's priority is the highest priority of any file it overlaps;
     * pieces overlapping only skipped files are not wanted — except pieces
     * that also overlap a wanted file, which must be fetched whole.
     */
    public static final class Picker {
        public final Meta meta;
        public final int[] filePriorities;
        public final boolean[] wanted;
        public final int[] piecePriority;
        public final int[] availability;
        private final Random random;

        public Picker(Meta meta, int[] filePriorities) {
            this(meta, filePriorities, new Random());
        }
        public Picker(Meta meta, int[] filePriorities, Random random) {
            this.meta = meta;
            this.filePriorities = filePriorities;
            this.random = random;
            int n = meta.pieceCount();
            wanted = new boolean[n];
            piecePriority = new int[n];
            availability = new int[n];
            for (int piece = 0; piece < n; piece++) {
                long start = piece * meta.pieceLength;
                long end = start + meta.pieceSize(piece);
                int best = 0;
                for (FileEntry f : meta.files) {
                    if (f.length == 0) continue;
                    if (f.offset < end && f.offset + f.length > start) {
                        int pr = f.index < filePriorities.length
                                ? filePriorities[f.index] : 1;
                        best = Math.max(best, pr);
                    }
                }
                piecePriority[piece] = best;
                wanted[piece] = best > 0;
            }
        }

        public void peerHas(byte[] bitfield, int delta) {
            for (int i = 0; i < availability.length; i++)
                if (hasPiece(bitfield, i))
                    availability[i] = Math.max(0, availability[i] + delta);
        }
        public void peerHave(int piece, int delta) {
            if (piece >= 0 && piece < availability.length)
                availability[piece] = Math.max(0, availability[piece] + delta);
        }

        public int wantedCount() {
            int n = 0;
            for (boolean w : wanted) if (w) n++;
            return n;
        }
        public long wantedBytes() {
            long total = 0;
            for (FileEntry f : meta.files)
                if (f.index < filePriorities.length && filePriorities[f.index] > 0)
                    total += f.length;
            return total;
        }
        public boolean complete(byte[] have) {
            for (int i = 0; i < wanted.length; i++)
                if (wanted[i] && !hasPiece(have, i)) return false;
            return true;
        }
        /** Verified bytes belonging to selected files (for progress). */
        public long downloadedBytes(byte[] have) {
            long total = 0;
            for (int i = 0; i < wanted.length; i++) {
                if (!wanted[i] || !hasPiece(have, i)) continue;
                long start = i * meta.pieceLength;
                long end = start + meta.pieceSize(i);
                for (FileEntry f : meta.files) {
                    if (f.index >= filePriorities.length
                            || filePriorities[f.index] == 0) continue;
                    long s = Math.max(start, f.offset);
                    long e = Math.min(end, f.offset + f.length);
                    if (e > s) total += e - s;
                }
            }
            return total;
        }

        /**
         * Next piece to request from a peer with {@code peerBitfield}.
         * {@code inFlight} marks pieces already fully requested elsewhere;
         * in endgame (everything left is in flight) duplicates are allowed.
         * Returns -1 when the peer has nothing we need.
         */
        public int pick(byte[] have, byte[] peerBitfield, boolean[] inFlight,
                        boolean endgame) {
            int bestPiece = -1, bestPriority = -1, bestAvailability = Integer.MAX_VALUE;
            int ties = 0;
            for (int i = 0; i < wanted.length; i++) {
                if (!wanted[i] || hasPiece(have, i)) continue;
                if (!hasPiece(peerBitfield, i)) continue;
                if (inFlight != null && inFlight[i] && !endgame) continue;
                int pr = piecePriority[i];
                int av = availability[i];
                if (pr > bestPriority
                        || (pr == bestPriority && av < bestAvailability)) {
                    bestPiece = i; bestPriority = pr; bestAvailability = av; ties = 1;
                } else if (pr == bestPriority && av == bestAvailability) {
                    ties++;
                    if (random.nextInt(ties) == 0) bestPiece = i;
                }
            }
            return bestPiece;
        }
    }
}
