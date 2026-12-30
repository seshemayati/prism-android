package com.sepehr.prism.proto;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;

/**
 * BitTorrent peer wire protocol (BEP 3) plus the extension protocol
 * (BEP 10) carrying ut_metadata (BEP 9, magnet metadata) and ut_pex
 * (BEP 11, peer exchange). Pure stream codec: the engine feeds it sockets,
 * tests feed it piped in-process streams.
 */
public final class PeerWire {
    private PeerWire() {}

    public static final int CHOKE = 0, UNCHOKE = 1, INTERESTED = 2,
            NOT_INTERESTED = 3, HAVE = 4, BITFIELD = 5, REQUEST = 6,
            PIECE = 7, CANCEL = 8, PORT = 9, EXTENDED = 20;
    public static final int BLOCK_SIZE = 16 * 1024;
    public static final int UT_METADATA = 1, UT_PEX = 2;
    private static final byte[] PROTOCOL =
            "BitTorrent protocol".getBytes(StandardCharsets.US_ASCII);

    public static byte[] handshake(byte[] infoHash, byte[] peerId) {
        byte[] out = new byte[68];
        out[0] = 19;
        System.arraycopy(PROTOCOL, 0, out, 1, 19);
        out[25] = 0x10; // BEP 10 extension protocol bit (reserved[5])
        System.arraycopy(infoHash, 0, out, 28, 20);
        System.arraycopy(peerId, 0, out, 48, 20);
        return out;
    }

    public static final class Handshake {
        public byte[] infoHash, peerId;
        public boolean extensions;
    }

    public static Handshake readHandshake(InputStream in) throws IOException {
        int pstrlen = in.read();
        if (pstrlen < 0) throw new EOFException("peer closed during handshake");
        byte[] rest = readFully(in, pstrlen + 48);
        Handshake h = new Handshake();
        byte[] reserved = Arrays.copyOfRange(rest, pstrlen, pstrlen + 8);
        h.extensions = (reserved[5] & 0x10) != 0;
        h.infoHash = Arrays.copyOfRange(rest, pstrlen + 8, pstrlen + 28);
        h.peerId = Arrays.copyOfRange(rest, pstrlen + 28, pstrlen + 48);
        String protocol = new String(rest, 0, pstrlen, StandardCharsets.US_ASCII);
        if (!protocol.equals("BitTorrent protocol"))
            throw new IOException("not a BitTorrent peer (" + protocol + ")");
        return h;
    }

    public static byte[] readFully(InputStream in, int length) throws IOException {
        byte[] out = new byte[length];
        int read = 0;
        while (read < length) {
            int n = in.read(out, read, length - read);
            if (n < 0) throw new EOFException("peer closed the connection");
            read += n;
        }
        return out;
    }

    public static final class Message {
        public int id;               // -1 = keepalive
        public byte[] payload = new byte[0];
        public int piece() { return intAt(payload, 0); }
        public int begin() { return intAt(payload, 4); }
        public int length() { return intAt(payload, 8); }
    }

    static int intAt(byte[] b, int offset) {
        return ((b[offset] & 0xff) << 24) | ((b[offset + 1] & 0xff) << 16)
                | ((b[offset + 2] & 0xff) << 8) | (b[offset + 3] & 0xff);
    }
    static void putInt(byte[] b, int offset, int value) {
        b[offset] = (byte) (value >> 24);
        b[offset + 1] = (byte) (value >> 16);
        b[offset + 2] = (byte) (value >> 8);
        b[offset + 3] = (byte) value;
    }

    /** One peer connection's message stream. Writes are synchronized. */
    public static final class Session {
        public final InputStream in;
        public final OutputStream out;
        public Handshake peerHandshake;
        /** Extension ids the peer assigned: name -> id (from its handshake). */
        public final Map<String, Integer> peerExtensions = new HashMap<>();
        public long peerMetadataSize = -1;
        public String peerClient = "";

        public Session(InputStream in, OutputStream out) {
            this.in = new BufferedInputStream(in, 64 * 1024);
            this.out = new BufferedOutputStream(out, 64 * 1024);
        }

        public void sendHandshake(byte[] infoHash, byte[] peerId) throws IOException {
            synchronized (out) {
                out.write(handshake(infoHash, peerId));
                out.flush();
            }
        }

        public Message readMessage() throws IOException {
            byte[] header = readFully(in, 4);
            int length = intAt(header, 0);
            Message m = new Message();
            if (length == 0) { m.id = -1; return m; }
            if (length < 0 || length > 4 * 1024 * 1024)
                throw new IOException("peer message too large: " + length);
            byte[] body = readFully(in, length);
            m.id = body[0] & 0xff;
            m.payload = Arrays.copyOfRange(body, 1, body.length);
            return m;
        }

        public void send(int id, byte[] payload) throws IOException {
            synchronized (out) {
                byte[] header = new byte[5];
                putInt(header, 0, payload.length + 1);
                header[4] = (byte) id;
                out.write(header);
                out.write(payload);
                out.flush();
            }
        }

        public void sendKeepalive() throws IOException {
            synchronized (out) {
                out.write(new byte[4]);
                out.flush();
            }
        }
        public void sendChoke() throws IOException { send(CHOKE, new byte[0]); }
        public void sendUnchoke() throws IOException { send(UNCHOKE, new byte[0]); }
        public void sendInterested() throws IOException { send(INTERESTED, new byte[0]); }
        public void sendNotInterested() throws IOException { send(NOT_INTERESTED, new byte[0]); }
        public void sendHave(int piece) throws IOException {
            byte[] p = new byte[4];
            putInt(p, 0, piece);
            send(HAVE, p);
        }
        public void sendBitfield(byte[] bitfield) throws IOException {
            send(BITFIELD, bitfield);
        }
        public void sendRequest(int piece, int begin, int length) throws IOException {
            byte[] p = new byte[12];
            putInt(p, 0, piece); putInt(p, 4, begin); putInt(p, 8, length);
            send(REQUEST, p);
        }
        public void sendCancel(int piece, int begin, int length) throws IOException {
            byte[] p = new byte[12];
            putInt(p, 0, piece); putInt(p, 4, begin); putInt(p, 8, length);
            send(CANCEL, p);
        }
        public void sendPiece(int piece, int begin, byte[] data, int off, int len)
                throws IOException {
            synchronized (out) {
                byte[] header = new byte[13];
                putInt(header, 0, 9 + len);
                header[4] = PIECE;
                putInt(header, 5, piece);
                putInt(header, 9, begin);
                out.write(header);
                out.write(data, off, len);
                out.flush();
            }
        }
        public void sendPort(int port) throws IOException {
            send(PORT, new byte[]{(byte) (port >> 8), (byte) port});
        }

        /** BEP 10 extension handshake advertising ut_metadata + ut_pex. */
        public void sendExtensionHandshake(long metadataSize, int listenPort)
                throws IOException {
            Map<String, Object> m = new LinkedHashMap<>();
            Map<String, Object> ids = new LinkedHashMap<>();
            ids.put("ut_metadata", (long) UT_METADATA);
            ids.put("ut_pex", (long) UT_PEX);
            m.put("m", ids);
            if (metadataSize > 0) m.put("metadata_size", metadataSize);
            if (listenPort > 0) m.put("p", (long) listenPort);
            m.put("v", "Prism 0.3.0");
            byte[] dict = Bencode.encode(m);
            byte[] payload = new byte[dict.length + 1];
            payload[0] = 0;
            System.arraycopy(dict, 0, payload, 1, dict.length);
            send(EXTENDED, payload);
        }

        /** Parse a peer extension handshake (extended id 0). */
        public void parseExtensionHandshake(byte[] payload) throws IOException {
            if (payload.length < 2 || payload[0] != 0) return;
            Map<String, Object> dict = Bencode.dict(Bencode.decode(
                    Arrays.copyOfRange(payload, 1, payload.length)));
            if (dict == null) return;
            Map<String, Object> ids = Bencode.dict(dict.get("m"));
            if (ids != null)
                for (Map.Entry<String, Object> e : ids.entrySet())
                    if (e.getValue() instanceof Number)
                        peerExtensions.put(e.getKey(),
                                ((Number) e.getValue()).intValue());
            peerMetadataSize = Bencode.num(dict, "metadata_size", -1);
            String v = Bencode.str(dict, "v");
            if (v != null) peerClient = v;
        }

        public int extensionId(String name) {
            Integer id = peerExtensions.get(name);
            return id == null ? -1 : id;
        }

        // ---- ut_metadata (BEP 9): 16 KiB metadata pieces ----
        public void sendMetadataRequest(int piece) throws IOException {
            int id = extensionId("ut_metadata");
            if (id < 0) throw new IOException("peer has no ut_metadata");
            Map<String, Object> dict = new LinkedHashMap<>();
            dict.put("msg_type", 0L);
            dict.put("piece", (long) piece);
            sendExtended(id, Bencode.encode(dict), null);
        }
        public void sendMetadataData(int piece, long totalSize, byte[] data)
                throws IOException {
            int id = extensionId("ut_metadata");
            if (id < 0) return;
            Map<String, Object> dict = new LinkedHashMap<>();
            dict.put("msg_type", 1L);
            dict.put("piece", (long) piece);
            dict.put("total_size", totalSize);
            sendExtended(id, Bencode.encode(dict), data);
        }
        public void sendMetadataReject(int piece) throws IOException {
            int id = extensionId("ut_metadata");
            if (id < 0) return;
            Map<String, Object> dict = new LinkedHashMap<>();
            dict.put("msg_type", 2L);
            dict.put("piece", (long) piece);
            sendExtended(id, Bencode.encode(dict), null);
        }

        /** ut_pex (BEP 11): compact added/dropped peer lists. */
        public void sendPex(List<byte[]> addedCompact, List<byte[]> droppedCompact)
                throws IOException {
            int id = extensionId("ut_pex");
            if (id < 0) return;
            Map<String, Object> dict = new LinkedHashMap<>();
            dict.put("added", concat(addedCompact));
            byte[] flags = new byte[addedCompact.size()];
            dict.put("added.f", flags);
            if (droppedCompact != null && !droppedCompact.isEmpty())
                dict.put("dropped", concat(droppedCompact));
            sendExtended(id, Bencode.encode(dict), null);
        }

        private void sendExtended(int extensionId, byte[] dict, byte[] tail)
                throws IOException {
            byte[] payload = new byte[1 + dict.length
                    + (tail == null ? 0 : tail.length)];
            payload[0] = (byte) extensionId;
            System.arraycopy(dict, 0, payload, 1, dict.length);
            if (tail != null)
                System.arraycopy(tail, 0, payload, 1 + dict.length, tail.length);
            send(EXTENDED, payload);
        }

        private static byte[] concat(List<byte[]> parts) {
            int total = 0;
            for (byte[] p : parts) total += p.length;
            byte[] out = new byte[total];
            int pos = 0;
            for (byte[] p : parts) {
                System.arraycopy(p, 0, out, pos, p.length);
                pos += p.length;
            }
            return out;
        }
    }

    /** Parsed extended message: which extension, its dict, raw tail. */
    public static final class Extended {
        public int extensionId;
        public Map<String, Object> dict;
        public byte[] tail = new byte[0];
    }

    public static Extended parseExtended(byte[] payload) throws IOException {
        if (payload.length < 1) throw new IOException("empty extended message");
        Extended e = new Extended();
        e.extensionId = payload[0] & 0xff;
        if (e.extensionId == 0) return e; // handshake, handled separately
        int[] end = new int[1];
        Object value = Bencode.decodePrefix(payload, 1, end);
        e.dict = Bencode.dict(value);
        if (end[0] < payload.length)
            e.tail = Arrays.copyOfRange(payload, end[0], payload.length);
        return e;
    }

    /** Compact peer encoding (4-byte IPv4 + 2-byte port). */
    public static byte[] compactPeer(String host, int port) {
        String[] parts = host.split("\\.");
        if (parts.length != 4) return null;
        byte[] out = new byte[6];
        try {
            for (int i = 0; i < 4; i++) out[i] = (byte) Integer.parseInt(parts[i]);
        } catch (Exception e) { return null; }
        out[4] = (byte) (port >> 8);
        out[5] = (byte) port;
        return out;
    }

    public static List<String> parseCompactPeers(byte[] data) {
        List<String> out = new ArrayList<>();
        if (data == null) return out;
        for (int i = 0; i + 6 <= data.length; i += 6) {
            out.add((data[i] & 0xff) + "." + (data[i + 1] & 0xff) + "."
                    + (data[i + 2] & 0xff) + "." + (data[i + 3] & 0xff)
                    + ":" + (((data[i + 4] & 0xff) << 8) | (data[i + 5] & 0xff)));
        }
        return out;
    }

    public static List<String> parseCompactPeers6(byte[] data) {
        List<String> out = new ArrayList<>();
        if (data == null) return out;
        for (int i = 0; i + 18 <= data.length; i += 18) {
            try {
                java.net.InetAddress addr = java.net.InetAddress.getByAddress(
                        Arrays.copyOfRange(data, i, i + 16));
                int port = ((data[i + 16] & 0xff) << 8) | (data[i + 17] & 0xff);
                out.add("[" + addr.getHostAddress() + "]:" + port);
            } catch (Exception ignored) {}
        }
        return out;
    }
}
