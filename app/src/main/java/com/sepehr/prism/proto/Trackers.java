package com.sepehr.prism.proto;

import java.io.IOException;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.*;

/**
 * Tracker announce: HTTP(S) trackers (compact and dictionary peer lists)
 * and UDP trackers (BEP 15). Packet encode/decode is pure and unit-tested;
 * the UDP client is a thin DatagramSocket wrapper with BEP 15 retries.
 */
public final class Trackers {
    private Trackers() {}

    public static final class Announce {
        public byte[] infoHash, peerId;
        public int port;
        public long uploaded, downloaded, left;
        public String event = "";      // started|completed|stopped|""
        public int numwant = 80;
        public String key = "";
    }

    public static final class Response {
        public int interval = 1800;
        public int complete = -1, incomplete = -1;
        public List<String> peers = new ArrayList<>(); // host:port
        public String warning = "";
    }

    // ------------------------------------------------------------ HTTP
    public static String httpAnnounceUrl(String tracker, Announce a) {
        StringBuilder url = new StringBuilder(tracker);
        url.append(tracker.contains("?") ? '&' : '?');
        url.append("info_hash=").append(percentEncode(a.infoHash));
        url.append("&peer_id=").append(percentEncode(a.peerId));
        url.append("&port=").append(a.port);
        url.append("&uploaded=").append(a.uploaded);
        url.append("&downloaded=").append(a.downloaded);
        url.append("&left=").append(a.left);
        url.append("&compact=1");
        url.append("&numwant=").append(a.numwant);
        if (!a.key.isEmpty()) url.append("&key=").append(a.key);
        if (!a.event.isEmpty()) url.append("&event=").append(a.event);
        return url.toString();
    }

    public static String percentEncode(byte[] bytes) {
        StringBuilder out = new StringBuilder();
        for (byte b : bytes) {
            int v = b & 0xff;
            if ((v >= 'A' && v <= 'Z') || (v >= 'a' && v <= 'z')
                    || (v >= '0' && v <= '9')
                    || v == '-' || v == '_' || v == '.' || v == '~') {
                out.append((char) v);
            } else {
                out.append(String.format(Locale.US, "%%%02X", v));
            }
        }
        return out.toString();
    }

    public static Response parseHttpResponse(byte[] body) throws IOException {
        Map<String, Object> dict = Bencode.dict(Bencode.decode(body));
        if (dict == null) throw new IOException("tracker response is not a dictionary");
        String failure = Bencode.str(dict, "failure reason");
        if (failure != null) throw new IOException("tracker: " + failure);
        Response r = new Response();
        r.interval = (int) Bencode.num(dict, "interval", 1800);
        r.complete = (int) Bencode.num(dict, "complete", -1);
        r.incomplete = (int) Bencode.num(dict, "incomplete", -1);
        String warning = Bencode.str(dict, "warning message");
        if (warning != null) r.warning = warning;
        Object peers = dict.get("peers");
        if (peers instanceof byte[]) {
            r.peers.addAll(PeerWire.parseCompactPeers((byte[]) peers));
        } else {
            List<Object> list = Bencode.list(peers);
            if (list != null) for (Object entry : list) {
                Map<String, Object> peer = Bencode.dict(entry);
                if (peer == null) continue;
                String ip = Bencode.str(peer, "ip");
                long port = Bencode.num(peer, "port", 0);
                if (ip != null && port > 0) r.peers.add(ip + ":" + port);
            }
        }
        byte[] peers6 = Bencode.bytes(dict, "peers6");
        if (peers6 != null) r.peers.addAll(PeerWire.parseCompactPeers6(peers6));
        return r;
    }

    public static Response announceHttp(Proto.Fetcher fetcher, String tracker,
                                        Announce a) throws IOException {
        Proto.FetchResult result = fetcher.open(httpAnnounceUrl(tracker, a),
                null, -1, -1);
        if (result.code >= 400) {
            result.close();
            throw new IOException("tracker HTTP " + result.code);
        }
        return parseHttpResponse(result.readAll());
    }

    // ------------------------------------------------------------ UDP (BEP 15)
    public static final long UDP_CONNECTION_ID = 0x41727101980L;
    public static final int ACTION_CONNECT = 0, ACTION_ANNOUNCE = 1,
            ACTION_SCRAPE = 2, ACTION_ERROR = 3;

    public static byte[] udpConnectRequest(int transactionId) {
        byte[] out = new byte[16];
        putLong(out, 0, UDP_CONNECTION_ID);
        putInt(out, 8, ACTION_CONNECT);
        putInt(out, 12, transactionId);
        return out;
    }

    public static long parseUdpConnectResponse(byte[] data, int transactionId)
            throws IOException {
        if (data.length < 16) throw new IOException("short UDP tracker reply");
        int action = getInt(data, 0);
        if (action == ACTION_ERROR)
            throw new IOException("UDP tracker: " + errorText(data));
        if (action != ACTION_CONNECT || getInt(data, 4) != transactionId)
            throw new IOException("unexpected UDP tracker reply");
        return getLong(data, 8);
    }

    public static byte[] udpAnnounceRequest(long connectionId, int transactionId,
                                            Announce a) {
        byte[] out = new byte[98];
        putLong(out, 0, connectionId);
        putInt(out, 8, ACTION_ANNOUNCE);
        putInt(out, 12, transactionId);
        System.arraycopy(a.infoHash, 0, out, 16, 20);
        System.arraycopy(a.peerId, 0, out, 36, 20);
        putLong(out, 56, a.downloaded);
        putLong(out, 64, a.left);
        putLong(out, 72, a.uploaded);
        putInt(out, 80, eventCode(a.event));
        putInt(out, 84, 0);                       // IP (default)
        int key = 0;
        try { key = Integer.parseInt(a.key, 16); } catch (Exception ignored) {}
        putInt(out, 88, key);
        putInt(out, 92, a.numwant);
        out[96] = (byte) (a.port >> 8);
        out[97] = (byte) a.port;
        return out;
    }

    public static int eventCode(String event) {
        if ("completed".equals(event)) return 1;
        if ("started".equals(event)) return 2;
        if ("stopped".equals(event)) return 3;
        return 0;
    }

    public static Response parseUdpAnnounceResponse(byte[] data, int transactionId)
            throws IOException {
        if (data.length < 20) throw new IOException("short UDP tracker reply");
        int action = getInt(data, 0);
        if (action == ACTION_ERROR)
            throw new IOException("UDP tracker: " + errorText(data));
        if (action != ACTION_ANNOUNCE || getInt(data, 4) != transactionId)
            throw new IOException("unexpected UDP tracker reply");
        Response r = new Response();
        r.interval = getInt(data, 8);
        r.incomplete = getInt(data, 12);
        r.complete = getInt(data, 16);
        r.peers.addAll(PeerWire.parseCompactPeers(
                Arrays.copyOfRange(data, 20, data.length)));
        return r;
    }

    private static String errorText(byte[] data) {
        if (data.length <= 8) return "error";
        return new String(data, 8, data.length - 8, StandardCharsets.UTF_8);
    }

    public interface UdpTransport {
        byte[] exchange(String host, int port, byte[] packet, int timeoutMs)
                throws IOException;
    }

    public static final class DatagramTransport implements UdpTransport {
        @Override public byte[] exchange(String host, int port, byte[] packet,
                                         int timeoutMs) throws IOException {
            try (DatagramSocket socket = new DatagramSocket()) {
                socket.setSoTimeout(timeoutMs);
                InetAddress address = InetAddress.getByName(host);
                socket.send(new DatagramPacket(packet, packet.length, address, port));
                byte[] buffer = new byte[65536];
                DatagramPacket reply = new DatagramPacket(buffer, buffer.length);
                socket.receive(reply);
                return Arrays.copyOf(reply.getData(), reply.getLength());
            }
        }
    }

    public static Response announceUdp(UdpTransport transport, String tracker,
                                       Announce a) throws IOException {
        URI uri;
        try { uri = URI.create(tracker); }
        catch (IllegalArgumentException e) {
            throw new IOException("bad UDP tracker: " + tracker, e);
        }
        String host = uri.getHost();
        int port = uri.getPort() > 0 ? uri.getPort() : 80;
        if (host == null) throw new IOException("bad UDP tracker: " + tracker);
        Random random = new Random();
        int connectTx = random.nextInt();
        long connectionId = -1;
        IOException last = null;
        for (int attempt = 0; attempt < 3 && connectionId < 0; attempt++) {
            try {
                byte[] reply = transport.exchange(host, port,
                        udpConnectRequest(connectTx), 15_000 * (1 << attempt));
                connectionId = parseUdpConnectResponse(reply, connectTx);
            } catch (IOException e) { last = e; }
        }
        if (connectionId < 0) throw last != null ? last
                : new IOException("UDP tracker did not answer");
        int announceTx = random.nextInt();
        for (int attempt = 0; attempt < 3; attempt++) {
            try {
                byte[] reply = transport.exchange(host, port,
                        udpAnnounceRequest(connectionId, announceTx, a),
                        15_000 * (1 << attempt));
                return parseUdpAnnounceResponse(reply, announceTx);
            } catch (IOException e) { last = e; }
        }
        throw last != null ? last : new IOException("UDP tracker did not answer");
    }

    public static void putInt(byte[] b, int offset, int value) {
        PeerWire.putInt(b, offset, value);
    }
    public static int getInt(byte[] b, int offset) {
        return PeerWire.intAt(b, offset);
    }
    public static void putLong(byte[] b, int offset, long value) {
        for (int i = 7; i >= 0; i--) {
            b[offset + i] = (byte) value;
            value >>= 8;
        }
    }
    public static long getLong(byte[] b, int offset) {
        long v = 0;
        for (int i = 0; i < 8; i++) v = (v << 8) | (b[offset + i] & 0xff);
        return v;
    }
}
