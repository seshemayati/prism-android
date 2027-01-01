package com.sepehr.prism.proto;

import com.sepehr.prism.core.ProxySpec;
import com.sepehr.prism.engine.RateLimiter;
import java.io.*;
import java.net.*;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

/**
 * BitTorrent engine (BEP 3/5/9/10/11/15): magnet metadata exchange,
 * HTTP(S)+UDP trackers, DHT, peer exchange, rarest-first + endgame piece
 * picking, SHA-1 verification, file selection/priorities, seeding with
 * ratio/time limits, incoming peer listener with NAT-PMP/UPnP mapping.
 *
 * Pieces are written through to the files as blocks arrive and verified by
 * reading the piece back; the persisted bitfield only ever marks verified
 * pieces, so resume after process death is exact.
 */
public final class TorrentEngine extends Proto.BaseRunner {

    public static final class Config {
        public Torrent.Meta meta;            // null for magnet until fetched
        public Torrent.Magnet magnet;        // null for .torrent
        public File contentDir;              // folder holding the content
        public boolean flat;                 // multi-file straight into dir
        public int[] priorities;             // per file 0 skip/1 normal/2 high
        public List<String> extraTrackers = new ArrayList<>();
        public Proto.Fetcher fetcher;        // HTTP trackers
        public ProxySpec proxy;              // SOCKS5 carries peer connections
        public int maxPeers = 60;
        public int listenPort = 0;           // 0 = 4240 (upstream default)
        public boolean dhtEnabled = true, pexEnabled = true;
        public boolean portMapEnabled = true;
        public long uploadLimit = 0;         // bytes/s, 0 = unlimited
        public double seedRatioLimit = 0;    // 0 = seed until stopped
        public long seedMinutesLimit = 0;    // 0 = no time limit
        public boolean metadataOnly;         // dialog metadata fetch
        public String resumeState = "";
    }

    public interface MetadataListener { void onMetadata(Torrent.Meta meta); }
    public volatile MetadataListener metadataListener;

    public static final class PeerInfo {
        public String address, client = "";
        public long downSpeed, upSpeed;
        public int progressPercent;
        public boolean choked, interested, seed;
    }

    public static final class TrackerInfo {
        public String url, error = "";
        public int peers = -1, seeds = -1, leechers = -1;
        public long lastAnnounce;
    }

    private final Config config;
    private final byte[] peerId = makePeerId();
    private final String key = Integer.toHexString(new Random().nextInt());
    private volatile Torrent.Meta meta;
    private volatile Torrent.Picker picker;
    private byte[] have = new byte[0];
    private PieceStore store;
    private final RateLimiter uploadLimiter;
    private final Map<String, Peer> peers = new ConcurrentHashMap<>();
    private final Set<String> knownPeers = ConcurrentHashMap.newKeySet();
    private final BlockingQueue<String> peerQueue = new LinkedBlockingQueue<>();
    private final Map<Integer, PieceState> activePieces = new ConcurrentHashMap<>();
    private final List<TrackerInfo> trackerInfos = new CopyOnWriteArrayList<>();
    private final AtomicLong sessionDownloaded = new AtomicLong();
    private Dht dht;
    private volatile boolean seeding;
    private volatile long seedingSince;
    private volatile boolean completeReportedLocal;
    private long nextAnnounceAt, nextDhtAt, nextUnchokeAt, nextPexAt;
    private int announceIntervalSec = 1800;
    private static final long MAX_METADATA_BYTES = 16L * 1024L * 1024L;
    private static final Random RNG = new Random();
    private volatile long lastVerifyCheckpointAt;
    private volatile long lastVerifyProgressAt;
    private boolean announcedStarted;

    private static byte[] makePeerId() {
        byte[] id = new byte[20];
        byte[] prefix = "-PR0300-".getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        System.arraycopy(prefix, 0, id, 0, prefix.length);
        Random random = new Random();
        for (int i = prefix.length; i < 20; i++)
            id[i] = (byte) ('0' + random.nextInt(10));
        return id;
    }

    public TorrentEngine(Config config, long speedLimit,
                         List<RateLimiter> extraLimiters, Proto.Events events) {
        super(events, speedLimit, extraLimiters);
        this.config = config;
        this.meta = config.meta;
        this.uploadLimiter = new RateLimiter(config.uploadLimit);
        Map<String, String> resume = Proto.decodeState(config.resumeState);
        uploadedBytes.set(Proto.stateLong(resume, "uploaded", 0));
        if (meta == null && resume.containsKey("meta")) {
            try {
                meta = Torrent.parseInfo(Proto.unb64(resume.get("meta")));
            } catch (Exception ignored) {}
        }
        if (config.priorities == null && resume.containsKey("priorities")) {
            String[] parts = resume.get("priorities").split(",");
            config.priorities = new int[parts.length];
            for (int i = 0; i < parts.length; i++)
                try { config.priorities[i] = Integer.parseInt(parts[i]); }
                catch (Exception ignored) { config.priorities[i] = 1; }
        }
    }

    public Torrent.Meta meta() { return meta; }
    public boolean isSeeding() { return seeding; }
    public int peerCount() { return peers.size(); }
    public List<TrackerInfo> trackers() { return new ArrayList<>(trackerInfos); }

    public byte[] infoHash() {
        if (meta != null && meta.infoHash != null) return meta.infoHash;
        return config.magnet == null ? null : config.magnet.infoHash;
    }

    @Override public String state() {
        Map<String, String> s = new LinkedHashMap<>();
        s.put("kind", "torrent");
        byte[] hash = infoHash();
        if (hash != null) s.put("infoHash", Proto.hex(hash));
        if (meta != null && config.magnet != null && meta.infoRaw != null)
            s.put("meta", Proto.b64(meta.infoRaw));
        synchronized (this) {
            s.put("bitfield", Proto.b64(have));
        }
        s.put("uploaded", String.valueOf(uploadedBytes.get()));
        if (config.priorities != null) {
            StringBuilder b = new StringBuilder();
            for (int p : config.priorities) {
                if (b.length() > 0) b.append(',');
                b.append(p);
            }
            s.put("priorities", b.toString());
        }
        return Proto.encodeState(s);
    }

    public synchronized void setPriorities(int[] priorities) {
        config.priorities = priorities;
        if (meta != null) {
            picker = new Torrent.Picker(meta, priorities);
            totalBytes = picker.wantedBytes();
            downloadedBytes.set(picker.downloadedBytes(have));
            checkpoint();
            progress();
            checkComplete();
        }
    }

    public int[] priorities() { return config.priorities; }

    public List<PeerInfo> peerInfos() {
        List<PeerInfo> out = new ArrayList<>();
        for (Peer peer : peers.values()) {
            PeerInfo info = new PeerInfo();
            info.address = peer.address;
            info.client = peer.session.peerClient;
            info.downSpeed = peer.downSpeed();
            info.upSpeed = peer.upSpeed();
            info.choked = peer.peerChoking;
            info.interested = peer.peerInterested;
            if (meta != null && meta.pieceCount() > 0) {
                int count = Torrent.countPieces(peer.bitfield, meta.pieceCount());
                info.progressPercent = count * 100 / meta.pieceCount();
                info.seed = count >= meta.pieceCount();
            }
            out.add(info);
        }
        out.sort((a, b) -> Long.compare(b.downSpeed, a.downSpeed));
        return out;
    }

    /** Pieces bitfield copy for the details pieces map. */
    public synchronized byte[] haveBitfield() { return have.clone(); }

    public long fileDownloaded(int fileIndex) {
        if (meta == null || picker == null || fileIndex < 0
                || fileIndex >= meta.files.size()) return 0;
        Torrent.FileEntry file = meta.files.get(fileIndex);
        long total = 0;
        synchronized (this) {
            for (int piece = 0; piece < meta.pieceCount(); piece++) {
                if (!Torrent.hasPiece(have, piece)) continue;
                long start = piece * meta.pieceLength;
                long end = start + meta.pieceSize(piece);
                long s = Math.max(start, file.offset);
                long e = Math.min(end, file.offset + file.length);
                if (e > s) total += e - s;
            }
        }
        return total;
    }

    // ------------------------------------------------------------ piece store
    interface PieceStore {
        void write(long offset, byte[] data, int off, int len) throws IOException;
        byte[] read(long offset, int len) throws IOException;
        void close();
    }

    static final class FileStore implements PieceStore {
        private final Torrent.Meta meta;
        private final File[] files;
        private final RandomAccessFile[] handles;

        FileStore(Torrent.Meta meta, File contentDir, boolean flat)
                throws IOException {
            this.meta = meta;
            files = new File[meta.files.size()];
            handles = new RandomAccessFile[meta.files.size()];
            for (Torrent.FileEntry entry : meta.files) {
                File file;
                if (meta.files.size() == 1) {
                    file = new File(contentDir, entry.path);
                } else if (flat) {
                    file = new File(contentDir, entry.path);
                } else {
                    file = new File(new File(contentDir, meta.name), entry.path);
                }
                files[entry.index] = file;
            }
        }

        File fileOf(int index) { return files[index]; }

        private RandomAccessFile handle(int index) throws IOException {
            if (handles[index] == null) {
                File file = files[index];
                if (file.getParentFile() != null) file.getParentFile().mkdirs();
                handles[index] = new RandomAccessFile(file, "rw");
                long wanted = meta.files.get(index).length;
                if (handles[index].length() < wanted)
                    handles[index].setLength(wanted);
            }
            return handles[index];
        }

        @Override public synchronized void write(long offset, byte[] data,
                                                 int off, int len) throws IOException {
            long pos = offset;
            int done = 0;
            while (done < len) {
                Torrent.FileEntry entry = fileAt(pos);
                if (entry == null) return;
                long inFile = pos - entry.offset;
                int chunk = (int) Math.min(len - done, entry.length - inFile);
                if (chunk <= 0) { pos++; continue; }
                RandomAccessFile raf = handle(entry.index);
                raf.seek(inFile);
                raf.write(data, off + done, chunk);
                done += chunk;
                pos += chunk;
            }
        }

        @Override public synchronized byte[] read(long offset, int len)
                throws IOException {
            byte[] out = new byte[len];
            long pos = offset;
            int done = 0;
            while (done < len) {
                Torrent.FileEntry entry = fileAt(pos);
                if (entry == null) break;
                long inFile = pos - entry.offset;
                int chunk = (int) Math.min(len - done, entry.length - inFile);
                if (chunk <= 0) { pos++; continue; }
                RandomAccessFile raf = handle(entry.index);
                raf.seek(inFile);
                raf.readFully(out, done, chunk);
                done += chunk;
                pos += chunk;
            }
            return out;
        }

        private Torrent.FileEntry fileAt(long offset) {
            // meta.files are in concatenated-stream order (offsets ascend).
            int lo = 0, hi = meta.files.size() - 1;
            while (lo <= hi) {
                int mid = (lo + hi) >>> 1;
                Torrent.FileEntry entry = meta.files.get(mid);
                if (offset < entry.offset) hi = mid - 1;
                else if (offset >= entry.offset + entry.length) lo = mid + 1;
                else return entry;
            }
            return null;
        }

        boolean anyFileExists() {
            for (File file : files) if (file.exists() && file.length() > 0) return true;
            return false;
        }

        @Override public synchronized void close() {
            for (int i = 0; i < handles.length; i++) {
                if (handles[i] != null) {
                    try { handles[i].close(); } catch (Exception ignored) {}
                    handles[i] = null;
                }
            }
        }
    }

    private static final class PieceState {
        final int piece;
        final int blocks;
        final boolean[] haveBlock;
        final boolean[] requestedBlock;
        final Set<String> contributors = ConcurrentHashMap.newKeySet();
        int haveCount;
        PieceState(int piece, long pieceSize) {
            this.piece = piece;
            this.blocks = (int) ((pieceSize + PeerWire.BLOCK_SIZE - 1)
                    / PeerWire.BLOCK_SIZE);
            haveBlock = new boolean[blocks];
            requestedBlock = new boolean[blocks];
        }
        synchronized boolean complete() { return haveCount >= blocks; }
        synchronized boolean fullyRequested() {
            for (int i = 0; i < blocks; i++)
                if (!haveBlock[i] && !requestedBlock[i]) return false;
            return true;
        }
    }

    // ------------------------------------------------------------ main loop
    @Override protected void run() throws Exception {
        byte[] hash = infoHash();
        if (hash == null)
            throw new IOException("v2-only magnet links cannot be downloaded yet");
        if (meta != null && meta.v2Only)
            throw new IOException("BitTorrent v2-only torrents are not "
                    + "supported yet (hybrid torrents work)");

        List<String> trackerUrls = new ArrayList<>();
        if (meta != null) trackerUrls.addAll(meta.trackers());
        if (config.magnet != null)
            for (String t : config.magnet.trackers)
                if (!trackerUrls.contains(t)) trackerUrls.add(t);
        boolean isPrivate = meta != null && meta.isPrivate;
        if (!isPrivate)
            for (String t : config.extraTrackers)
                if (!trackerUrls.contains(t)) trackerUrls.add(t);
        for (String url : trackerUrls) {
            TrackerInfo info = new TrackerInfo();
            info.url = url;
            trackerInfos.add(info);
        }
        if (config.magnet != null)
            for (String peer : config.magnet.peers) queuePeer(peer);

        int listenPort = Listener.acquire(this, config.listenPort);
        if (config.portMapEnabled && listenPort > 0) {
            Thread mapper = new Thread(() -> PortMap.mapTcpPort(listenPort),
                    "prism-portmap");
            mapper.setDaemon(true);
            mapper.start();
        }
        if (config.dhtEnabled && !isPrivate) {
            try {
                dht = new Dht(new Dht.DatagramTransport(listenPort));
                dht.start();
            } catch (Exception e) {
                dht = null;
            }
        }

        try {
            if (meta != null) initFromMeta();
            events.onProbed(totalBytes, true);
            announce("started");
            announcedStarted = true;
            nextAnnounceAt = System.currentTimeMillis()
                    + announceIntervalSec * 1000L;
            if (dht != null) {
                Thread dhtThread = new Thread(this::dhtRound, "prism-dht-round");
                dhtThread.setDaemon(true);
                dhtThread.start();
                nextDhtAt = System.currentTimeMillis() + 15 * 60 * 1000;
            }

            while (!stopRequested()) {
                connectQueuedPeers();
                long now = System.currentTimeMillis();
                if (now >= nextAnnounceAt) {
                    announce("");
                    nextAnnounceAt = now + announceIntervalSec * 1000L;
                }
                if (dht != null && now >= nextDhtAt) {
                    Thread t = new Thread(this::dhtRound, "prism-dht-round");
                    t.setDaemon(true);
                    t.start();
                    nextDhtAt = now + 15 * 60 * 1000;
                }
                if (now >= nextUnchokeAt) {
                    unchokeRound();
                    nextUnchokeAt = now + 10_000;
                }
                if (config.pexEnabled && now >= nextPexAt) {
                    pexRound();
                    nextPexAt = now + 60_000;
                }
                if (seeding && seedLimitReached()) break;
                if (config.metadataOnly && meta != null) break;
                progress();
                Thread.sleep(500);
            }
            if (announcedStarted && !config.metadataOnly) announce("stopped");
        } finally {
            for (Peer peer : peers.values()) peer.close();
            peers.clear();
            if (dht != null) dht.stop();
            Listener.release(this);
            if (store != null) store.close();
        }
        if (config.metadataOnly && meta != null && !completedReported()) {
            checkpoint();
            reportCompleted(0);
        }
    }

    private boolean seedLimitReached() {
        long seededMs = System.currentTimeMillis() - seedingSince;
        if (config.seedMinutesLimit > 0
                && seededMs >= config.seedMinutesLimit * 60_000L) return true;
        if (config.seedRatioLimit > 0 && totalBytes > 0) {
            double ratio = (double) uploadedBytes.get() / totalBytes;
            if (ratio >= config.seedRatioLimit) return true;
        }
        return false;
    }

    private synchronized void initFromMeta() throws IOException {
        if (config.priorities == null
                || config.priorities.length != meta.files.size()) {
            int[] priorities = new int[meta.files.size()];
            Arrays.fill(priorities, 1);
            if (config.priorities != null)
                System.arraycopy(config.priorities, 0, priorities, 0,
                        Math.min(priorities.length, config.priorities.length));
            config.priorities = priorities;
        }
        picker = new Torrent.Picker(meta, config.priorities);
        totalBytes = picker.wantedBytes();
        Map<String, String> resume = Proto.decodeState(config.resumeState);
        byte[] saved = Proto.unb64(resume.getOrDefault("bitfield", ""));
        have = Torrent.newBitfield(meta.pieceCount());
        if (saved.length == have.length) System.arraycopy(saved, 0, have, 0, saved.length);
        if (!config.metadataOnly) {
            FileStore fileStore = new FileStore(meta, config.contentDir, config.flat);
            store = fileStore;
            if (Torrent.countPieces(have, meta.pieceCount()) == 0
                    && fileStore.anyFileExists()) {
                checkExistingPieces(fileStore);
            }
        }
        downloadedBytes.set(picker.downloadedBytes(have));
        activeConns = peers.size();
        if (metadataListener != null) metadataListener.onMetadata(meta);
        checkComplete();
    }

    /** Re-hash pieces already on disk (re-added torrent / lost state). */
    private void checkExistingPieces(FileStore fileStore) {
        for (int piece = 0; piece < meta.pieceCount(); piece++) {
            if (!picker.wanted[piece]) continue;
            try {
                byte[] data = fileStore.read(piece * meta.pieceLength,
                        (int) meta.pieceSize(piece));
                if (Arrays.equals(Torrent.sha1(data), meta.pieceHashes.get(piece)))
                    Torrent.setPiece(have, piece);
            } catch (Exception ignored) {}
            if (stopRequested()) return;
        }
        checkpoint();
    }

    private synchronized void checkComplete() {
        if (meta == null || picker == null || completeReportedLocal) return;
        if (!picker.complete(have)) return;
        completeReportedLocal = true;
        seeding = true;
        seedingSince = System.currentTimeMillis();
        downloadedBytes.set(totalBytes);
        checkpoint();
        progress();
        reportCompleted(totalBytes);
        Thread announcer = new Thread(() -> announce("completed"),
                "prism-tracker");
        announcer.setDaemon(true);
        announcer.start();
        for (Peer peer : peers.values()) {
            try { peer.session.sendNotInterested(); } catch (Exception ignored) {}
        }
    }

    // ------------------------------------------------------------ discovery
    private void queuePeer(String address) {
        if (address == null || address.isEmpty()) return;
        if (knownPeers.add(address)) peerQueue.offer(address);
    }

    private void announce(String event) {
        byte[] hash = infoHash();
        if (hash == null) return;
        for (TrackerInfo info : trackerInfos) {
            Thread thread = new Thread(() -> announceOne(info, hash, event),
                    "prism-tracker");
            thread.setDaemon(true);
            thread.start();
        }
    }

    private void announceOne(TrackerInfo info, byte[] hash, String event) {
        Trackers.Announce announce = new Trackers.Announce();
        announce.infoHash = hash;
        announce.peerId = peerId;
        announce.port = Listener.actualPort();
        announce.uploaded = uploadedBytes.get();
        announce.downloaded = sessionDownloaded.get();
        announce.left = Math.max(0, totalBytes - downloadedBytes.get());
        announce.event = event;
        announce.key = key;
        try {
            Trackers.Response response;
            String url = info.url.toLowerCase(Locale.ROOT);
            if (url.startsWith("udp://")) {
                response = Trackers.announceUdp(
                        new Trackers.DatagramTransport(), info.url, announce);
            } else if (url.startsWith("http://") || url.startsWith("https://")) {
                if (config.fetcher == null)
                    throw new IOException("no HTTP fetcher");
                response = Trackers.announceHttp(config.fetcher, info.url, announce);
            } else {
                throw new IOException("unsupported tracker scheme");
            }
            info.peers = response.peers.size();
            info.seeds = response.complete;
            info.leechers = response.incomplete;
            info.error = response.warning;
            info.lastAnnounce = System.currentTimeMillis();
            if (response.interval > 0)
                announceIntervalSec = Math.max(60, response.interval);
            for (String peer : response.peers) queuePeer(peer);
        } catch (Exception e) {
            info.error = String.valueOf(e.getMessage());
            info.lastAnnounce = System.currentTimeMillis();
        }
    }

    private void dhtRound() {
        if (dht == null) return;
        try {
            List<String> found = dht.getPeersAndAnnounce(infoHash(),
                    Listener.actualPort());
            for (String peer : found) queuePeer(peer);
        } catch (Exception ignored) {}
    }

    // ------------------------------------------------------------ peers
    private void connectQueuedPeers() {
        while (peers.size() < config.maxPeers && !stopRequested()) {
            String address = peerQueue.poll();
            if (address == null) return;
            if (peers.containsKey(address)) continue;
            Thread thread = new Thread(() -> connectPeer(address),
                    "prism-peer-connect");
            thread.setDaemon(true);
            thread.start();
        }
        activeConns = peers.size();
    }

    private Socket openPeerSocket(String host, int port) throws IOException {
        Socket socket;
        if (config.proxy != null && config.proxy.isExplicit()
                && "socks5".equals(config.proxy.mode)) {
            socket = new Socket(new Proxy(Proxy.Type.SOCKS,
                    new InetSocketAddress(config.proxy.host, config.proxy.port)));
        } else {
            socket = new Socket();
        }
        try {
            socket.connect(new InetSocketAddress(host, port), 10_000);
            socket.setSoTimeout(120_000);
        } catch (IOException | RuntimeException e) {
            try { socket.close(); } catch (Exception ignored) {}
            throw e;
        }
        return socket;
    }

    private void connectPeer(String address) {
        String host;
        int port;
        try {
            int colon = address.lastIndexOf(':');
            if (colon <= 0 || colon + 1 >= address.length()) return;
            host = address.substring(0, colon).replace("[", "").replace("]", "");
            port = Integer.parseInt(address.substring(colon + 1));
            if (port <= 0 || port > 65535) return;
        } catch (Exception e) {
            return;
        }
        Socket socket = null;
        try {
            socket = openPeerSocket(host, port);
            PeerWire.Session session = new PeerWire.Session(
                    socket.getInputStream(), socket.getOutputStream());
            session.sendHandshake(infoHash(), peerId);
            PeerWire.Handshake handshake = PeerWire.readHandshake(session.in);
            if (!Arrays.equals(handshake.infoHash, infoHash())) {
                socket.close();
                return;
            }
            session.peerHandshake = handshake;
            Peer peer = new Peer(address, socket, session);
            if (peers.putIfAbsent(address, peer) != null) {
                socket.close();
                return;
            }
            peer.start();
        } catch (Exception ignored) {
            if (socket != null)
                try { socket.close(); } catch (Exception ignored2) {}
            knownPeers.remove(address); // may be rediscovered later
        }
    }

    /** Incoming peer from the shared listener (handshake already read). */
    void acceptPeer(Socket socket, PeerWire.Handshake handshake, InputStream in) {
        try {
            String address = socket.getInetAddress().getHostAddress()
                    + ":" + socket.getPort();
            PeerWire.Session session = new PeerWire.Session(
                    in, socket.getOutputStream());
            session.sendHandshake(infoHash(), peerId);
            session.peerHandshake = handshake;
            Peer peer = new Peer(address, socket, session);
            if (peers.putIfAbsent(address, peer) != null) {
                socket.close();
                return;
            }
            knownPeers.add(address);
            peer.start();
        } catch (Exception e) {
            try { socket.close(); } catch (Exception ignored) {}
        }
    }

    private void unchokeRound() {
        List<Peer> interested = new ArrayList<>();
        for (Peer peer : peers.values())
            if (peer.peerInterested) interested.add(peer);
        interested.sort((a, b) -> Long.compare(
                seeding ? b.upSpeed() : b.downSpeed(),
                seeding ? a.upSpeed() : a.downSpeed()));
        int regular = 4;
        Peer optimistic = null;
        if (interested.size() > regular) {
            List<Peer> rest = interested.subList(regular, interested.size());
            optimistic = rest.get(RNG.nextInt(rest.size()));
        }
        for (int i = 0; i < interested.size(); i++) {
            Peer peer = interested.get(i);
            boolean unchoke = i < regular || peer == optimistic;
            try {
                if (unchoke && peer.weChoking) {
                    peer.weChoking = false;
                    peer.session.sendUnchoke();
                } else if (!unchoke && !peer.weChoking) {
                    peer.weChoking = true;
                    peer.session.sendChoke();
                }
            } catch (Exception ignored) {}
        }
        // Keepalive + interest refresh.
        for (Peer peer : peers.values()) {
            try {
                if (System.currentTimeMillis() - peer.lastSentAt > 60_000)
                    peer.session.sendKeepalive();
            } catch (Exception ignored) {}
        }
    }

    private void pexRound() {
        if (meta != null && meta.isPrivate) return;
        List<byte[]> compact = new ArrayList<>();
        for (Peer peer : peers.values()) {
            int colon = peer.address.lastIndexOf(':');
            if (colon <= 0 || colon + 1 >= peer.address.length()) continue;
            byte[] entry;
            try {
                entry = PeerWire.compactPeer(
                        peer.address.substring(0, colon),
                        Integer.parseInt(peer.address.substring(colon + 1)));
            } catch (NumberFormatException e) { continue; }
            if (entry != null) compact.add(entry);
            if (compact.size() >= 50) break;
        }
        if (compact.isEmpty()) return;
        for (Peer peer : peers.values()) {
            try { peer.session.sendPex(compact, null); }
            catch (Exception ignored) {}
        }
    }

    // ------------------------------------------------------------ piece logic
    private boolean endgame() {
        if (meta == null || picker == null) return false;
        synchronized (this) {
            for (int piece = 0; piece < meta.pieceCount(); piece++) {
                if (!picker.wanted[piece] || Torrent.hasPiece(have, piece))
                    continue;
                PieceState state = activePieces.get(piece);
                if (state == null || !state.fullyRequested()) return false;
            }
            return true;
        }
    }

    private boolean[] inFlightFlags() {
        boolean[] flags = new boolean[meta.pieceCount()];
        for (PieceState state : activePieces.values())
            if (state.fullyRequested()) flags[state.piece] = true;
        return flags;
    }

    /** Assign up to pipeline block requests to a peer. */
    private void requestBlocks(Peer peer) {
        if (meta == null || picker == null || peer.peerChoking) return;
        if (picker.complete(have)) return;
        boolean endgame = endgame();
        while (peer.outstanding.size() < 5 && !stopRequested()) {
            int piece = -1;
            // Prefer continuing a piece this peer already serves.
            for (int[] request : peer.outstanding) {
                PieceState state = activePieces.get(request[0]);
                if (state != null && !state.complete()) { piece = request[0]; break; }
            }
            if (piece < 0) {
                synchronized (this) {
                    piece = picker.pick(have, peer.bitfield,
                            inFlightFlags(), endgame);
                }
            }
            if (piece < 0) return;
            PieceState state = activePieces.computeIfAbsent(piece,
                    p -> new PieceState(p, meta.pieceSize(p)));
            int block = -1;
            synchronized (state) {
                for (int i = 0; i < state.blocks; i++) {
                    if (state.haveBlock[i]) continue;
                    if (state.requestedBlock[i] && !endgame) continue;
                    if (peer.hasOutstanding(piece, i * PeerWire.BLOCK_SIZE))
                        continue;
                    block = i;
                    break;
                }
                if (block >= 0) state.requestedBlock[block] = true;
            }
            if (block < 0) {
                if (!endgame) return;
                // Endgame duplicate already requested from this peer.
                return;
            }
            int begin = block * PeerWire.BLOCK_SIZE;
            int length = (int) Math.min(PeerWire.BLOCK_SIZE,
                    meta.pieceSize(piece) - begin);
            try {
                peer.session.sendRequest(piece, begin, length);
                peer.outstanding.add(new int[]{piece, begin, length});
                peer.lastSentAt = System.currentTimeMillis();
            } catch (IOException e) {
                peer.close();
                return;
            }
        }
    }

    private void onBlock(Peer peer, int piece, int begin, byte[] data)
            throws IOException {
        if (meta == null || piece < 0 || piece >= meta.pieceCount()) return;
        // A block must lie inside its piece; otherwise a hostile/buggy peer
        // could write over neighbouring pieces in the store.
        if (data == null || data.length == 0 || begin < 0
                || (long) begin + data.length > meta.pieceSize(piece)) return;
        PieceState state = activePieces.get(piece);
        if (state == null) return;
        int block = begin / PeerWire.BLOCK_SIZE;
        peer.outstanding.removeIf(r -> r[0] == piece && r[1] == begin);
        synchronized (this) {
            if (Torrent.hasPiece(have, piece)) return;
        }
        if (!throttle(Math.max(1, data.length))) return;
        store.write(piece * meta.pieceLength + begin, data, 0, data.length);
        sessionDownloaded.addAndGet(data.length);
        peer.downBytes.addAndGet(data.length);
        boolean pieceComplete;
        synchronized (state) {
            if (block < state.blocks && !state.haveBlock[block]) {
                state.haveBlock[block] = true;
                state.haveCount++;
            }
            state.contributors.add(peer.address);
            pieceComplete = state.complete();
        }
        // Endgame: cancel duplicate requests for this block elsewhere.
        for (Peer other : peers.values()) {
            if (other == peer) continue;
            for (int[] request : new ArrayList<>(other.outstanding)) {
                if (request[0] == piece && request[1] == begin) {
                    try {
                        other.session.sendCancel(piece, begin, request[2]);
                    } catch (Exception ignored) {}
                    other.outstanding.remove(request);
                }
            }
        }
        if (pieceComplete) verifyPiece(state);
        requestBlocks(peer);
    }

    private void verifyPiece(PieceState state) throws IOException {
        byte[] data = store.read(state.piece * meta.pieceLength,
                (int) meta.pieceSize(state.piece));
        boolean ok = Arrays.equals(Torrent.sha1(data),
                meta.pieceHashes.get(state.piece));
        activePieces.remove(state.piece);
        if (ok) {
            synchronized (this) { Torrent.setPiece(have, state.piece); }
            downloadedBytes.set(picker.downloadedBytes(have));
            long now = System.currentTimeMillis();
            if (now - lastVerifyCheckpointAt >= 2000) {
                lastVerifyCheckpointAt = now;
                checkpoint();
            }
            if (now - lastVerifyProgressAt >= 250) {
                lastVerifyProgressAt = now;
                progress();
            }
            for (Peer peer : peers.values()) {
                try { peer.session.sendHave(state.piece); }
                catch (Exception ignored) {}
            }
            updateInterest();
            checkComplete();
        } else {
            // Corrupt piece: drop it; a sole contributor is disconnected.
            if (state.contributors.size() == 1) {
                Peer bad = peers.get(state.contributors.iterator().next());
                if (bad != null) bad.close();
            }
        }
    }

    private void updateInterest() {
        if (meta == null || picker == null) return;
        for (Peer peer : peers.values()) {
            boolean interested = false;
            synchronized (this) {
                for (int piece = 0; piece < meta.pieceCount(); piece++) {
                    if (picker.wanted[piece] && !Torrent.hasPiece(have, piece)
                            && Torrent.hasPiece(peer.bitfield, piece)) {
                        interested = true;
                        break;
                    }
                }
            }
            if (interested != peer.weInterested) {
                peer.weInterested = interested;
                try {
                    if (interested) peer.session.sendInterested();
                    else peer.session.sendNotInterested();
                } catch (Exception ignored) {}
            }
        }
    }

    // ------------------------------------------------------------ metadata
    private final Map<Integer, byte[]> metadataPieces = new ConcurrentHashMap<>();
    private volatile long metadataSize = -1;

    private void maybeRequestMetadata(Peer peer) {
        if (meta != null) return;
        if (peer.session.peerMetadataSize > 0
                && peer.session.peerMetadataSize <= MAX_METADATA_BYTES)
            metadataSize = peer.session.peerMetadataSize;
        if (metadataSize <= 0 || metadataSize > MAX_METADATA_BYTES) return;
        int pieces = (int) ((metadataSize + PeerWire.BLOCK_SIZE - 1)
                / PeerWire.BLOCK_SIZE);
        for (int i = 0; i < pieces; i++) {
            if (!metadataPieces.containsKey(i)
                    && peer.metadataRequested.add(i)) {
                try { peer.session.sendMetadataRequest(i); }
                catch (Exception ignored) {}
                return; // one at a time per peer; next on reply
            }
        }
    }

    private void onMetadataData(Peer peer, Map<String, Object> dict, byte[] data)
            throws IOException {
        long pieceLong = Bencode.num(dict, "piece", -1);
        long total = Bencode.num(dict, "total_size", -1);
        if (pieceLong < 0 || total <= 0 || total > MAX_METADATA_BYTES) return;
        if (data == null || data.length > PeerWire.BLOCK_SIZE) return;
        int pieces = (int) ((total + PeerWire.BLOCK_SIZE - 1)
                / PeerWire.BLOCK_SIZE);
        if (pieceLong >= pieces) return;
        int piece = (int) pieceLong;
        metadataSize = total;
        metadataPieces.put(piece, data);
        if (metadataPieces.size() >= pieces) {
            byte[] info = new byte[(int) total];
            for (int i = 0; i < pieces; i++) {
                byte[] part = metadataPieces.get(i);
                if (part == null) return;
                int dstOff = i * PeerWire.BLOCK_SIZE;
                if (dstOff < 0 || dstOff >= info.length) return;
                int copyLen = Math.min(part.length, info.length - dstOff);
                if (copyLen > 0)
                    System.arraycopy(part, 0, info, dstOff, copyLen);
            }
            if (!Arrays.equals(Torrent.sha1(info), infoHash())) {
                metadataPieces.clear();
                peer.close();
                return;
            }
            meta = Torrent.parseInfo(info);
            if (meta.v2Only)
                throw new IOException("BitTorrent v2-only torrents are not "
                        + "supported yet (hybrid torrents work)");
            initFromMeta();
            events.onProbed(totalBytes, true);
            checkpoint();
            for (Peer p : peers.values()) {
                p.bitfield = Torrent.newBitfield(meta.pieceCount());
                sendBitfieldAndInterest(p);
            }
        } else {
            maybeRequestMetadata(peer);
        }
    }

    private void sendBitfieldAndInterest(Peer peer) {
        if (meta == null) return;
        try {
            synchronized (this) {
                if (Torrent.countPieces(have, meta.pieceCount()) > 0)
                    peer.session.sendBitfield(have.clone());
            }
        } catch (Exception ignored) {}
        updateInterest();
    }

    // ------------------------------------------------------------ peer
    private final class Peer {
        final String address;
        final Socket socket;
        final PeerWire.Session session;
        volatile byte[] bitfield = new byte[0];
        volatile boolean peerChoking = true, peerInterested;
        volatile boolean weChoking = true, weInterested;
        volatile long lastSentAt = System.currentTimeMillis();
        final List<int[]> outstanding = new CopyOnWriteArrayList<>();
        final Set<Integer> metadataRequested = ConcurrentHashMap.newKeySet();
        final AtomicLong downBytes = new AtomicLong(), upBytes = new AtomicLong();
        private long lastDownSample, lastUpSample, downSpeed, upSpeed;
        private long lastSampleAt = System.currentTimeMillis();
        volatile boolean closed;

        Peer(String address, Socket socket, PeerWire.Session session) {
            this.address = address;
            this.socket = socket;
            this.session = session;
            if (meta != null) bitfield = Torrent.newBitfield(meta.pieceCount());
        }

        boolean hasOutstanding(int piece, int begin) {
            for (int[] r : outstanding)
                if (r[0] == piece && r[1] == begin) return true;
            return false;
        }

        synchronized long downSpeed() { sample(); return downSpeed; }
        synchronized long upSpeed() { sample(); return upSpeed; }
        private void sample() {
            long now = System.currentTimeMillis();
            if (now - lastSampleAt >= 1000) {
                downSpeed = (downBytes.get() - lastDownSample) * 1000
                        / (now - lastSampleAt);
                upSpeed = (upBytes.get() - lastUpSample) * 1000
                        / (now - lastSampleAt);
                lastDownSample = downBytes.get();
                lastUpSample = upBytes.get();
                lastSampleAt = now;
            }
        }

        void start() {
            Thread thread = new Thread(this::readLoop, "prism-peer");
            thread.setDaemon(true);
            thread.start();
            try {
                session.sendExtensionHandshake(
                        meta == null ? -1 : meta.infoRaw.length,
                        Listener.actualPort());
            } catch (Exception ignored) {}
            sendBitfieldAndInterest(this);
        }

        void close() {
            closed = true;
            try { socket.close(); } catch (Exception ignored) {}
        }

        private void readLoop() {
            try {
                while (!closed && !stopRequested()) {
                    PeerWire.Message message = session.readMessage();
                    switch (message.id) {
                        case -1: break; // keepalive
                        case PeerWire.CHOKE:
                            peerChoking = true;
                            outstanding.clear();
                            break;
                        case PeerWire.UNCHOKE:
                            peerChoking = false;
                            requestBlocks(this);
                            break;
                        case PeerWire.INTERESTED:
                            peerInterested = true;
                            break;
                        case PeerWire.NOT_INTERESTED:
                            peerInterested = false;
                            break;
                        case PeerWire.HAVE: {
                            if (message.payload == null
                                    || message.payload.length < 4) break;
                            int piece = message.piece();
                            if (meta != null && piece >= 0
                                    && piece < meta.pieceCount()) {
                                if (bitfield.length
                                        < Torrent.newBitfield(meta.pieceCount()).length)
                                    bitfield = Torrent.newBitfield(meta.pieceCount());
                                if (!Torrent.hasPiece(bitfield, piece)) {
                                    Torrent.setPiece(bitfield, piece);
                                    if (picker != null) picker.peerHave(piece, 1);
                                }
                                updateInterest();
                                requestBlocks(this);
                            }
                            break;
                        }
                        case PeerWire.BITFIELD:
                            bitfield = message.payload;
                            if (picker != null) picker.peerHas(bitfield, 1);
                            updateInterest();
                            requestBlocks(this);
                            break;
                        case PeerWire.REQUEST:
                            if (message.payload != null
                                    && message.payload.length >= 12)
                                serveRequest(message);
                            break;
                        case PeerWire.PIECE: {
                            if (message.payload == null
                                    || message.payload.length < 8) break;
                            byte[] data = Arrays.copyOfRange(message.payload, 8,
                                    message.payload.length);
                            onBlock(this, message.piece(), message.begin(), data);
                            break;
                        }
                        case PeerWire.CANCEL:
                            break;
                        case PeerWire.PORT:
                            break;
                        case PeerWire.EXTENDED:
                            onExtended(message.payload);
                            break;
                        default:
                            break;
                    }
                }
            } catch (Exception ignored) {
            } finally {
                peers.remove(address);
                if (picker != null && bitfield.length > 0)
                    picker.peerHas(bitfield, -1);
                // Release blocks this peer was fetching.
                for (int[] request : outstanding) {
                    PieceState state = activePieces.get(request[0]);
                    if (state != null) {
                        synchronized (state) {
                            int block = request[1] / PeerWire.BLOCK_SIZE;
                            if (block < state.blocks && !state.haveBlock[block])
                                state.requestedBlock[block] = false;
                        }
                    }
                }
                close();
                activeConns = peers.size();
            }
        }

        private void serveRequest(PeerWire.Message message) throws IOException {
            if (weChoking || meta == null || store == null) return;
            int piece = message.piece();
            int begin = message.begin();
            int length = message.length();
            if (piece < 0 || piece >= meta.pieceCount()
                    || begin < 0 || length <= 0 || length > 128 * 1024
                    || (long) begin + length > meta.pieceSize(piece)) return;
            synchronized (TorrentEngine.this) {
                if (!Torrent.hasPiece(have, piece)) return;
            }
            if (!uploadLimiter.acquire(length)) return;
            byte[] data = store.read(piece * meta.pieceLength + begin, length);
            session.sendPiece(piece, begin, data, 0, length);
            upBytes.addAndGet(length);
            uploadedBytes.addAndGet(length);
            lastSentAt = System.currentTimeMillis();
        }

        private void onExtended(byte[] payload) throws IOException {
            if (payload.length == 0) return;
            if (payload[0] == 0) {
                session.parseExtensionHandshake(payload);
                maybeRequestMetadata(this);
                return;
            }
            PeerWire.Extended extended = PeerWire.parseExtended(payload);
            if (extended.extensionId == PeerWire.UT_METADATA
                    && extended.dict != null) {
                long type = Bencode.num(extended.dict, "msg_type", -1);
                int piece = (int) Bencode.num(extended.dict, "piece", -1);
                if (type == 0) {
                    // Metadata request from the peer.
                    if (meta != null && meta.infoRaw != null && piece >= 0) {
                        int start = piece * PeerWire.BLOCK_SIZE;
                        if (start < meta.infoRaw.length) {
                            int len = Math.min(PeerWire.BLOCK_SIZE,
                                    meta.infoRaw.length - start);
                            session.sendMetadataData(piece, meta.infoRaw.length,
                                    Arrays.copyOfRange(meta.infoRaw, start,
                                            start + len));
                        } else {
                            session.sendMetadataReject(piece);
                        }
                    } else {
                        session.sendMetadataReject(piece);
                    }
                } else if (type == 1) {
                    onMetadataData(this, extended.dict, extended.tail);
                } else if (type == 2) {
                    metadataRequested.remove(piece);
                }
            } else if (extended.extensionId == PeerWire.UT_PEX
                    && extended.dict != null) {
                if (meta != null && meta.isPrivate) return;
                byte[] added = Bencode.bytes(extended.dict, "added");
                for (String peer : PeerWire.parseCompactPeers(added))
                    queuePeer(peer);
            }
        }
    }

    // ------------------------------------------------------------ listener
    /** Shared incoming-peer listener, refcounted across torrent engines. */
    static final class Listener {
        private static ServerSocket server;
        private static final Map<String, TorrentEngine> engines =
                new ConcurrentHashMap<>();
        private static int port;

        static synchronized int acquire(TorrentEngine engine, int wantedPort) {
            byte[] hash = engine.infoHash();
            if (hash != null) engines.put(Proto.hex(hash), engine);
            if (server != null && !server.isClosed()) return port;
            int[] candidates = wantedPort > 0
                    ? new int[]{wantedPort, 0}
                    : new int[]{4240, 0};
            for (int candidate : candidates) {
                try {
                    server = new ServerSocket(candidate);
                    port = server.getLocalPort();
                    Thread thread = new Thread(Listener::acceptLoop,
                            "prism-peer-listener");
                    thread.setDaemon(true);
                    thread.start();
                    return port;
                } catch (IOException ignored) {}
            }
            return 0;
        }

        static synchronized void release(TorrentEngine engine) {
            byte[] hash = engine.infoHash();
            if (hash != null) engines.remove(Proto.hex(hash), engine);
            if (engines.isEmpty() && server != null) {
                try { server.close(); } catch (Exception ignored) {}
                server = null;
                port = 0;
            }
        }

        static int actualPort() { return port; }

        private static void acceptLoop() {
            while (server != null && !server.isClosed()) {
                Socket socket;
                try {
                    socket = server.accept();
                } catch (IOException e) {
                    return;
                }
                Thread thread = new Thread(() -> {
                    try {
                        socket.setSoTimeout(30_000);
                        InputStream in = new BufferedInputStream(
                                socket.getInputStream());
                        PeerWire.Handshake handshake =
                                PeerWire.readHandshake(in);
                        TorrentEngine engine = engines.get(
                                Proto.hex(handshake.infoHash));
                        if (engine == null || engine.peers.size()
                                >= engine.config.maxPeers) {
                            socket.close();
                            return;
                        }
                        socket.setSoTimeout(120_000);
                        engine.acceptPeer(socket, handshake, in);
                    } catch (Exception e) {
                        try { socket.close(); } catch (Exception ignored) {}
                    }
                }, "prism-peer-accept");
                thread.setDaemon(true);
                thread.start();
            }
        }
    }
}
