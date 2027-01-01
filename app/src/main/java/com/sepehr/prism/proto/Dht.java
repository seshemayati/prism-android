package com.sepehr.prism.proto;

import java.io.IOException;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.*;

/**
 * Mainline DHT (BEP 5): KRPC over UDP, Kademlia routing table (160 buckets,
 * k=8), ping / find_node / get_peers / announce_peer both as client
 * (iterative lookup, alpha=3) and server (answers queries, stores peer
 * announcements with rotating tokens). Bootstrap nodes are the public
 * defaults librqbit (upstream's torrent engine) also uses.
 * The UDP transport is abstracted for in-process tests.
 */
public final class Dht {
    public static final String[][] BOOTSTRAP = {
        {"router.bittorrent.com", "6881"},
        {"router.utorrent.com", "6881"},
        {"dht.transmissionbt.com", "6881"},
    };
    public static final int K = 8;
    private static final int ALPHA = 3;

    public interface Transport {
        void send(String host, int port, byte[] packet) throws IOException;
        /** Next packet, or null on timeout. Packet: {host, port, bytes}. */
        Packet receive(int timeoutMs) throws IOException;
        void close();
    }

    public static final class Packet {
        public String host;
        public int port;
        public byte[] data;
    }

    public static final class DatagramTransport implements Transport {
        private final DatagramSocket socket;
        public DatagramTransport(int port) throws IOException {
            socket = new DatagramSocket(port);
        }
        public int localPort() { return socket.getLocalPort(); }
        @Override public void send(String host, int port, byte[] packet)
                throws IOException {
            socket.send(new DatagramPacket(packet, packet.length,
                    InetAddress.getByName(host), port));
        }
        @Override public Packet receive(int timeoutMs) throws IOException {
            socket.setSoTimeout(timeoutMs);
            byte[] buffer = new byte[65536];
            DatagramPacket datagram = new DatagramPacket(buffer, buffer.length);
            try {
                socket.receive(datagram);
            } catch (SocketTimeoutException e) {
                return null;
            }
            Packet p = new Packet();
            p.host = datagram.getAddress().getHostAddress();
            p.port = datagram.getPort();
            p.data = Arrays.copyOf(datagram.getData(), datagram.getLength());
            return p;
        }
        @Override public void close() { socket.close(); }
    }

    public static final class Node {
        public byte[] id;
        public String host;
        public int port;
        public long lastSeen;
        public Node(byte[] id, String host, int port) {
            this.id = id; this.host = host; this.port = port;
            this.lastSeen = System.currentTimeMillis();
        }
        public String address() { return host + ":" + port; }
    }

    // ------------------------------------------------------------ KRPC codec
    public static byte[] query(String transactionId, String method,
                               Map<String, Object> args) {
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("t", transactionId.getBytes(StandardCharsets.US_ASCII));
        root.put("y", "q".getBytes(StandardCharsets.US_ASCII));
        root.put("q", method.getBytes(StandardCharsets.US_ASCII));
        root.put("a", args);
        return Bencode.encode(root);
    }

    public static byte[] response(String transactionId, Map<String, Object> values) {
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("t", transactionId.getBytes(StandardCharsets.US_ASCII));
        root.put("y", "r".getBytes(StandardCharsets.US_ASCII));
        root.put("r", values);
        return Bencode.encode(root);
    }

    public static byte[] error(String transactionId, int code, String message) {
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("t", transactionId.getBytes(StandardCharsets.US_ASCII));
        root.put("y", "e".getBytes(StandardCharsets.US_ASCII));
        List<Object> err = new ArrayList<>();
        err.add((long) code);
        err.add(message.getBytes(StandardCharsets.UTF_8));
        root.put("e", err);
        return Bencode.encode(root);
    }

    /** Compact node info: 20-byte id + 4-byte IPv4 + 2-byte port each. */
    public static byte[] compactNodes(List<Node> nodes) {
        byte[] out = new byte[nodes.size() * 26];
        int pos = 0;
        for (Node n : nodes) {
            System.arraycopy(n.id, 0, out, pos, 20);
            byte[] peer = PeerWire.compactPeer(n.host, n.port);
            if (peer != null) System.arraycopy(peer, 0, out, pos + 20, 6);
            pos += 26;
        }
        return out;
    }

    public static List<Node> parseCompactNodes(byte[] data) {
        List<Node> out = new ArrayList<>();
        if (data == null) return out;
        for (int i = 0; i + 26 <= data.length; i += 26) {
            byte[] id = Arrays.copyOfRange(data, i, i + 20);
            String host = (data[i + 20] & 0xff) + "." + (data[i + 21] & 0xff)
                    + "." + (data[i + 22] & 0xff) + "." + (data[i + 23] & 0xff);
            int port = ((data[i + 24] & 0xff) << 8) | (data[i + 25] & 0xff);
            if (port > 0) out.add(new Node(id, host, port));
        }
        return out;
    }

    /** Bucket index = position of first differing bit (0 = farthest). */
    public static int bucketIndex(byte[] ownId, byte[] otherId) {
        for (int i = 0; i < 20; i++) {
            int xor = (ownId[i] ^ otherId[i]) & 0xff;
            if (xor != 0) return i * 8 + Integer.numberOfLeadingZeros(xor) - 24;
        }
        return 159;
    }

    public static int compareDistance(byte[] target, byte[] a, byte[] b) {
        for (int i = 0; i < 20; i++) {
            int da = (target[i] ^ a[i]) & 0xff;
            int db = (target[i] ^ b[i]) & 0xff;
            if (da != db) return da - db;
        }
        return 0;
    }

    // ------------------------------------------------------------ node
    public final byte[] ownId;
    private final Transport transport;
    private final List<List<Node>> buckets = new ArrayList<>();
    private final Map<String, CompletableFuture<Map<String, Object>>> pending =
            new ConcurrentHashMap<>();
    private final Map<String, List<String>> announcedPeers =
            new ConcurrentHashMap<>(); // infoHash hex -> host:port
    private final Map<String, Long> announcedAt = new ConcurrentHashMap<>();
    private volatile boolean running;
    private Thread receiver;
    private int txCounter;
    private static final java.security.SecureRandom RNG = new java.security.SecureRandom();
    private static final long PEER_TTL_MS = 30L * 60L * 1000L;
    private byte[] tokenSecret = randomBytes(8);
    private byte[] prevTokenSecret;
    private long tokenSecretAt = System.currentTimeMillis();
    private long lastPruneAt = System.currentTimeMillis();

    public Dht(Transport transport) {
        this.transport = transport;
        this.ownId = randomBytes(20);
        for (int i = 0; i < 160; i++) buckets.add(new ArrayList<>());
    }

    static byte[] randomBytes(int n) {
        byte[] out = new byte[n];
        RNG.nextBytes(out);
        return out;
    }

    public void start() {
        running = true;
        receiver = new Thread(this::receiveLoop, "prism-dht");
        receiver.setDaemon(true);
        receiver.start();
    }

    public void stop() {
        running = false;
        transport.close();
    }

    public int nodeCount() {
        int n = 0;
        synchronized (buckets) {
            for (List<Node> bucket : buckets) n += bucket.size();
        }
        return n;
    }

    public void addNode(Node node) {
        if (Arrays.equals(node.id, ownId)) return;
        synchronized (buckets) {
            List<Node> bucket = buckets.get(bucketIndex(ownId, node.id));
            for (Node existing : bucket) {
                if (Arrays.equals(existing.id, node.id)) {
                    existing.host = node.host;
                    existing.port = node.port;
                    existing.lastSeen = System.currentTimeMillis();
                    return;
                }
            }
            if (bucket.size() < K) bucket.add(node);
            else {
                // Evict the stalest entry only if it has been silent >15 min.
                Node stalest = null;
                for (Node n : bucket)
                    if (stalest == null || n.lastSeen < stalest.lastSeen)
                        stalest = n;
                if (stalest != null && System.currentTimeMillis()
                        - stalest.lastSeen > 15 * 60 * 1000) {
                    bucket.remove(stalest);
                    bucket.add(node);
                }
            }
        }
    }

    public List<Node> closest(byte[] target, int count) {
        List<Node> all = new ArrayList<>();
        synchronized (buckets) {
            for (List<Node> bucket : buckets) all.addAll(bucket);
        }
        all.sort((a, b) -> compareDistance(target, a.id, b.id));
        return all.size() > count ? new ArrayList<>(all.subList(0, count)) : all;
    }

    private void receiveLoop() {
        while (running) {
            Packet packet;
            try {
                packet = transport.receive(1000);
            } catch (IOException e) {
                if (running) continue;
                break;
            }
            if (packet == null) continue;
            try {
                handle(packet);
            } catch (Exception ignored) {}
        }
    }

    private void handle(Packet packet) throws IOException {
        Map<String, Object> root = Bencode.dict(Bencode.decode(packet.data));
        if (root == null) return;
        String type = Bencode.str(root, "y");
        byte[] txBytes = Bencode.bytes(root, "t");
        String tx = txBytes == null ? ""
                : new String(txBytes, StandardCharsets.ISO_8859_1);
        if ("r".equals(type)) {
            Map<String, Object> values = Bencode.dict(root.get("r"));
            if (values != null) {
                byte[] id = Bencode.bytes(values, "id");
                if (id != null && id.length == 20)
                    addNode(new Node(id, packet.host, packet.port));
                CompletableFuture<Map<String, Object>> future = pending.remove(tx);
                if (future != null) future.complete(values);
            }
        } else if ("q".equals(type)) {
            String method = Bencode.str(root, "q");
            Map<String, Object> args = Bencode.dict(root.get("a"));
            if (method == null || args == null) return;
            byte[] id = Bencode.bytes(args, "id");
            if (id != null && id.length == 20)
                addNode(new Node(id, packet.host, packet.port));
            Map<String, Object> reply = new LinkedHashMap<>();
            reply.put("id", ownId);
            switch (method) {
                case "ping":
                    break;
                case "find_node": {
                    byte[] target = Bencode.bytes(args, "target");
                    if (target != null)
                        reply.put("nodes", compactNodes(closest(target, K)));
                    break;
                }
                case "get_peers": {
                    byte[] infoHash = Bencode.bytes(args, "info_hash");
                    if (infoHash == null) break;
                    reply.put("token", tokenFor(packet.host));
                    List<String> peers = announcedPeers.get(Proto.hex(infoHash));
                    if (peers != null && !peers.isEmpty()) {
                        List<Object> values = new ArrayList<>();
                        for (String peer : peers) {
                            int colon = peer.lastIndexOf(':');
                            if (colon <= 0 || colon + 1 >= peer.length()) continue;
                            try {
                                byte[] compact = PeerWire.compactPeer(
                                        peer.substring(0, colon),
                                        Integer.parseInt(peer.substring(colon + 1)));
                                if (compact != null) values.add(compact);
                            } catch (NumberFormatException ignored) {}
                        }
                        reply.put("values", values);
                    } else {
                        reply.put("nodes", compactNodes(closest(infoHash, K)));
                    }
                    break;
                }
                case "announce_peer": {
                    byte[] infoHash = Bencode.bytes(args, "info_hash");
                    byte[] token = Bencode.bytes(args, "token");
                    if (infoHash == null || token == null
                            || !isValidToken(packet.host, token)) {
                        transport.send(packet.host, packet.port,
                                error(tx, 203, "bad token"));
                        return;
                    }
                    pruneExpiredPeers();
                    long implied = Bencode.num(args, "implied_port", 0);
                    int port = implied != 0 ? packet.port
                            : (int) Bencode.num(args, "port", packet.port);
                    String key = Proto.hex(infoHash);
                    List<String> peers = announcedPeers.computeIfAbsent(key,
                            k -> new CopyOnWriteArrayList<>());
                    String address = packet.host + ":" + port;
                    if (!peers.contains(address)) peers.add(address);
                    announcedAt.put(key, System.currentTimeMillis());
                    break;
                }
                default:
                    transport.send(packet.host, packet.port,
                            error(tx, 204, "unknown method"));
                    return;
            }
            transport.send(packet.host, packet.port, response(tx, reply));
        }
    }

    private void pruneExpiredPeers() {
        long now = System.currentTimeMillis();
        if (now - lastPruneAt < 5 * 60 * 1000L) return;
        lastPruneAt = now;
        for (Iterator<Map.Entry<String, Long>> it = announcedAt.entrySet().iterator(); it.hasNext();) {
            Map.Entry<String, Long> e = it.next();
            if (now - e.getValue() > PEER_TTL_MS) {
                announcedPeers.remove(e.getKey());
                it.remove();
            }
        }
    }

    synchronized byte[] tokenFor(String host) {
        long now = System.currentTimeMillis();
        if (now - tokenSecretAt > 10 * 60 * 1000L) {
            prevTokenSecret = tokenSecret;
            tokenSecret = randomBytes(8);
            tokenSecretAt = now;
        }
        return computeToken(host, tokenSecret);
    }

    private synchronized boolean isValidToken(String host, byte[] token) {
        byte[] current = tokenFor(host);
        if (Arrays.equals(token, current)) return true;
        return prevTokenSecret != null && Arrays.equals(token, computeToken(host, prevTokenSecret));
    }

    private static byte[] computeToken(String host, byte[] secret) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-1");
            md.update(host.getBytes(StandardCharsets.UTF_8));
            md.update(secret);
            return Arrays.copyOf(md.digest(), 8);
        } catch (Exception e) {
            return new byte[8];
        }
    }

    private Map<String, Object> rpc(Node node, String method,
                                    Map<String, Object> args, int timeoutMs) {
        String tx;
        synchronized (this) { tx = "p" + (txCounter++); }
        CompletableFuture<Map<String, Object>> future = new CompletableFuture<>();
        pending.put(tx, future);
        try {
            Map<String, Object> full = new LinkedHashMap<>(args);
            full.put("id", ownId);
            transport.send(node.host, node.port, query(tx, method, full));
            return future.get(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (Exception e) {
            return null;
        } finally {
            pending.remove(tx);
        }
    }

    /** Join the DHT: find_node(ownId) against the bootstrap nodes. */
    public void bootstrap() {
        List<Node> seeds = new ArrayList<>();
        for (String[] boot : BOOTSTRAP)
            seeds.add(new Node(randomBytes(20), boot[0],
                    Integer.parseInt(boot[1])));
        lookup(ownId, true);
        for (Node seed : seeds) {
            Map<String, Object> args = new LinkedHashMap<>();
            args.put("target", ownId);
            Map<String, Object> reply = rpc(seed, "find_node", args, 5000);
            if (reply != null) {
                for (Node n : parseCompactNodes(Bencode.bytes(reply, "nodes")))
                    addNode(n);
            }
        }
        lookup(ownId, true);
    }

    /**
     * Iterative lookup. For get_peers (findNodeOnly=false) also collects
     * peer addresses and the tokens needed to announce ourselves.
     */
    public LookupResult lookup(byte[] target, boolean findNodeOnly) {
        LookupResult result = new LookupResult();
        if (!findNodeOnly) {
            List<String> own = announcedPeers.get(Proto.hex(target));
            if (own != null) result.peers.addAll(own);
        }
        Set<String> queried = new HashSet<>();
        List<Node> candidates = closest(target, K);
        for (int round = 0; round < 8; round++) {
            List<Node> batch = new ArrayList<>();
            for (Node n : candidates) {
                if (queried.contains(n.address())) continue;
                batch.add(n);
                if (batch.size() >= ALPHA) break;
            }
            if (batch.isEmpty()) break;
            boolean progressed = false;
            for (Node node : batch) {
                queried.add(node.address());
                Map<String, Object> args = new LinkedHashMap<>();
                Map<String, Object> reply;
                if (findNodeOnly) {
                    args.put("target", target);
                    reply = rpc(node, "find_node", args, 3000);
                } else {
                    args.put("info_hash", target);
                    reply = rpc(node, "get_peers", args, 3000);
                }
                if (reply == null) continue;
                progressed = true;
                byte[] token = Bencode.bytes(reply, "token");
                if (token != null) result.tokens.put(node, token);
                List<Object> values = Bencode.list(reply.get("values"));
                if (values != null) for (Object v : values)
                    if (v instanceof byte[])
                        result.peers.addAll(PeerWire.parseCompactPeers((byte[]) v));
                for (Node n : parseCompactNodes(Bencode.bytes(reply, "nodes"))) {
                    if (Arrays.equals(n.id, ownId)) continue;
                    addNode(n);
                    boolean known = false;
                    for (Node c : candidates)
                        if (Arrays.equals(c.id, n.id)) known = true;
                    if (!known) candidates.add(n);
                }
            }
            candidates.sort((a, b) -> compareDistance(target, a.id, b.id));
            if (candidates.size() > K * 2)
                candidates = new ArrayList<>(candidates.subList(0, K * 2));
            if (!progressed) break;
        }
        result.closest = candidates.size() > K
                ? new ArrayList<>(candidates.subList(0, K)) : candidates;
        return result;
    }

    public static final class LookupResult {
        public List<String> peers = new ArrayList<>();
        public List<Node> closest = new ArrayList<>();
        public Map<Node, byte[]> tokens = new LinkedHashMap<>();
    }

    /** get_peers + announce_peer for one torrent; returns peer addresses. */
    public List<String> getPeersAndAnnounce(byte[] infoHash, int listenPort) {
        if (nodeCount() == 0) bootstrap();
        LookupResult result = lookup(infoHash, false);
        if (listenPort > 0) {
            for (Map.Entry<Node, byte[]> e : result.tokens.entrySet()) {
                Map<String, Object> args = new LinkedHashMap<>();
                args.put("info_hash", infoHash);
                args.put("port", (long) listenPort);
                args.put("token", e.getValue());
                rpc(e.getKey(), "announce_peer", args, 2000);
            }
        }
        return result.peers;
    }
}
