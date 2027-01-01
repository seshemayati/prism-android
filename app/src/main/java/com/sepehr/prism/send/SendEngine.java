package com.sepehr.prism.send;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.database.Cursor;
import android.net.Uri;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.provider.DocumentsContract;
import android.provider.OpenableColumns;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import com.sepehr.prism.core.Json;
import com.sepehr.prism.data.Db;
import com.sepehr.prism.data.Models;
import com.sepehr.prism.data.SecretBox;
import com.sepehr.prism.data.Settings;
import com.sepehr.prism.data.Storage;
import com.sepehr.prism.engine.Sink;
import com.sepehr.prism.i18n.I18n;
import com.sepehr.prism.service.Manager;
import com.sepehr.prism.ui.SendActivity;
import java.io.*;
import java.math.BigInteger;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import java.text.SimpleDateFormat;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import javax.net.ssl.*;
import javax.security.auth.x500.X500Principal;

/**
 * Prism Send runtime (Android): LocalSend protocol v2 over HTTPS with a
 * self-signed certificate kept in AndroidKeyStore (stable fingerprint,
 * upstream identity.rs), multicast discovery on 224.0.0.167:53317 with
 * broadcast + subnet-scan fallbacks, an HTTP(S) receive server
 * (/api/localsend/v2/{register,info,prepare-upload,upload,cancel} plus
 * Prism's /api/prism/v1/upload-part), and the sending client with PIN,
 * per-file/overall progress and cancel. Listens while the Prism Send
 * screen is open or a transfer is running (foreground service), like
 * upstream listens while its window is open.
 *
 * Peer certificates are accepted per protocol (no CA on a LAN); identity
 * is the certificate fingerprint. A device already proven by its
 * certificate is pinned: nothing is sent to a different certificate at
 * its address (upstream GHSA-65fm-7m56-7r96 behaviour).
 */
public final class SendEngine {
    // ------------------------------------------------------------ model
    public interface Listener {
        void onStatus();
        void onDevices();
        void onRequest(IncomingRequest request);
        void onRequestClosed(String id, String reason);
        void onMessage(TextMessage message);
        void onTransfer(Transfer transfer);
        void onNeedPin(String transferId, String device, boolean wrong);
        void onHistory();
    }

    public static final class Device {
        public String id, alias, model, deviceType, ip, fingerprint;
        public int port;
        public boolean https, verified, prism, favourite, manual;
        public long lastSeen;
    }

    public static final class FileProgress {
        public String id, name, state = "waiting", path;
        public long size, done;
    }

    public static final class Transfer {
        public String id, direction, error, text, folder;
        public Device device;
        public LocalSend.State state = LocalSend.State.PREPARING;
        public List<FileProgress> files = new ArrayList<>();
        public int fileCount;
        public long total, done, speed, startedAt, finishedAt;
        public boolean fast;
        // runtime
        final AtomicBoolean cancelled = new AtomicBoolean();
        final AtomicLong doneCounter = new AtomicLong();
        final Map<String, AtomicLong> fileDone = new ConcurrentHashMap<>();
        final List<HttpURLConnection> activeConns =
                Collections.synchronizedList(new ArrayList<HttpURLConnection>());
        volatile String remoteSession;
        volatile Device target;
        volatile CountDownLatch pinLatch;
        volatile String pinGiven;
        long lastDone, lastTickMs;
        double ema;
    }

    public static final class IncomingRequest {
        public String id, ip, folderLabel;
        public Device device;
        public boolean verified;
        public List<FileProgress> files = new ArrayList<>();
        public int fileCount;
        public long total, freeSpace = -1, at;
    }

    public static final class TextMessage {
        public String id, text;
        public Device device;
        public long at;
    }

    public static final class HistoryEntry {
        public String id, direction, device, text, folder;
        public long at, total;
        public List<String> names = new ArrayList<>();
        public List<String> paths = new ArrayList<>();
        public int fileCount;
        public boolean ok;
    }

    public static final class Status {
        public boolean running, https = true, multicast, otherPort, pinSet,
                scanning;
        public String alias = "", fingerprint = "", problem, detail;
        public int port = LocalSend.DEFAULT_PORT;
        public List<String> interfaces = new ArrayList<>(); // "Wi-Fi · 192.168.1.5"
    }

    /** Something to send: a SAF document/tree, or text. */
    public static final class OutItem {
        public Uri uri;          // document or tree uri
        public boolean tree;
        public String text;
        public static OutItem file(Uri uri) {
            OutItem o = new OutItem(); o.uri = uri; return o;
        }
        public static OutItem folder(Uri treeUri) {
            OutItem o = new OutItem(); o.uri = treeUri; o.tree = true; return o;
        }
        public static OutItem text(String text) {
            OutItem o = new OutItem(); o.text = text; return o;
        }
    }

    private static final class OutFile {
        String id, name, mime, text, modified;
        Uri uri;
        long size;
    }

    private static final class InFile {
        LocalSend.FileDto dto;
        String rel, token, targetUri, displayPath;
        boolean busy, done, failed;
        final List<long[]> rangesDone = new ArrayList<>();
        final List<long[]> rangesBusy = new ArrayList<>();
        final AtomicLong received = new AtomicLong();
    }

    private static final class Incoming {
        String id, ip;
        Device peer;
        boolean verified, accepted;
        String folderUri, folderLabel;   // SAF tree or "" for MediaStore
        final LinkedHashMap<String, InFile> files = new LinkedHashMap<>();
        final CountDownLatch decide = new CountDownLatch(1);
        volatile Boolean decision;       // null until answered
        volatile List<String> acceptedIds;
        final AtomicBoolean cancelled = new AtomicBoolean();
    }

    private static final class Iface {
        String name, ip;
        int prefix;
        int rank;
    }

    // ------------------------------------------------------------ state
    private static SendEngine instance;
    public static synchronized SendEngine get(Context ctx) {
        if (instance == null) instance = new SendEngine(ctx.getApplicationContext());
        return instance;
    }

    private final Context ctx;
    private final Settings settings;
    private final List<Listener> listeners = new CopyOnWriteArrayList<>();
    private final Map<String, Device> devices = new LinkedHashMap<>();
    private final Map<String, Transfer> transfers = new LinkedHashMap<>();
    private final List<HistoryEntry> history = new ArrayList<>();
    private final LocalSend.PinGate pinGate = new LocalSend.PinGate();
    private final ExecutorService io = Executors.newCachedThreadPool();
    private final Map<String, Long> answeredAt = new ConcurrentHashMap<>();
    private final Map<String, Long> askedAt = new ConcurrentHashMap<>();

    private volatile boolean running;
    private volatile boolean uiOpen;
    private ServerSocket serverSocket;
    private MulticastSocket discoverySocket;
    private WifiManager.MulticastLock multicastLock;
    private Thread serverThread, discoveryThread, tickThread;
    private String alias = "", fingerprint = "", pin = "";
    private int port = LocalSend.DEFAULT_PORT;
    private boolean https = true, otherPort, multicastJoined, scanning;
    private String problem, detail;
    private List<Iface> ifaces = new ArrayList<>();
    private Incoming incoming;
    private KeyStore keyStore;
    private boolean historyLoaded;
    private volatile List<Map<String, Object>> cachedFavourites;

    private SendEngine(Context ctx) {
        this.ctx = ctx;
        settings = new Settings(ctx);
    }

    public void addListener(Listener l) { listeners.add(l); }
    public void removeListener(Listener l) { listeners.remove(l); }
    public boolean isRunning() { return running; }
    public void setUiOpen(boolean open) { uiOpen = open; }
    public boolean isUiOpen() { return uiOpen; }

    public boolean anyActiveTransfer() {
        synchronized (transfers) {
            for (Transfer t : transfers.values())
                if (t.state.isActive()) return true;
        }
        return incoming != null;
    }

    // ------------------------------------------------------------ config
    private void loadConfig() {
        alias = LocalSend.cleanAlias(settings.sendAlias());
        if (alias.isEmpty()) {
            alias = LocalSend.randomName(new SecureRandom());
            settings.put("send.alias", alias);
        }
        pin = SecretBox.decrypt(settings.sendPinEnc());
        https = settings.sendHttps();
        int p = settings.sendPort();
        port = p >= 1 && p <= 65535 ? p : LocalSend.DEFAULT_PORT;
    }

    public String alias() { return alias; }
    public String fingerprint() { return fingerprint; }

    public Status status() {
        Status s = new Status();
        s.running = running;
        s.alias = alias;
        s.fingerprint = fingerprint;
        s.port = port;
        s.https = https;
        s.multicast = multicastJoined;
        s.problem = problem;
        s.detail = detail;
        s.otherPort = otherPort;
        s.pinSet = pin != null && !pin.isEmpty();
        s.scanning = scanning;
        for (Iface i : ifaces)
            s.interfaces.add(kindLabel(i.name) + " · " + i.ip);
        return s;
    }

    private static String kindLabel(String name) {
        String n = name.toLowerCase(Locale.ROOT);
        if (n.contains("wlan") || n.contains("wifi") || n.contains("wi-fi"))
            return "Wi-Fi";
        if (n.contains("eth") || n.contains("en")) return "Cable";
        if (n.contains("tun") || n.contains("vpn")) return "VPN";
        return "Network";
    }

    public List<Device> devices() {
        List<Device> out;
        synchronized (devices) { out = new ArrayList<>(devices.values()); }
        Collections.sort(out, new Comparator<Device>() {
            @Override public int compare(Device a, Device b) {
                if (a.favourite != b.favourite) return a.favourite ? -1 : 1;
                return a.alias.toLowerCase(Locale.ROOT)
                        .compareTo(b.alias.toLowerCase(Locale.ROOT));
            }
        });
        return out;
    }

    public List<Transfer> transfers() {
        synchronized (transfers) {
            return new ArrayList<>(transfers.values());
        }
    }

    public List<HistoryEntry> history() {
        loadHistory();
        synchronized (history) { return new ArrayList<>(history); }
    }

    public IncomingRequest pendingRequest() {
        Incoming inc = incoming;
        if (inc == null || inc.accepted) return null;
        return requestOf(inc);
    }

    // ---------------------------------------------------------- identity
    private static final String KEY_ALIAS = "prism-send";

    /**
     * Self-signed certificate in AndroidKeyStore (CN=Prism Send, O=Prism,
     * 2025–2055 like upstream): the private key never leaves the keystore
     * and the fingerprint stays the same across starts.
     */
    private synchronized KeyStore identity() throws Exception {
        if (keyStore != null) return keyStore;
        KeyStore ks = KeyStore.getInstance("AndroidKeyStore");
        ks.load(null);
        if (!ks.containsAlias(KEY_ALIAS)) {
            Calendar from = Calendar.getInstance();
            from.set(2025, 0, 1, 0, 0, 0);
            Calendar to = Calendar.getInstance();
            to.set(2055, 0, 1, 0, 0, 0);
            KeyPairGenerator gen = KeyPairGenerator.getInstance(
                    KeyProperties.KEY_ALGORITHM_RSA, "AndroidKeyStore");
            gen.initialize(new KeyGenParameterSpec.Builder(KEY_ALIAS,
                    KeyProperties.PURPOSE_SIGN | KeyProperties.PURPOSE_VERIFY)
                    .setKeySize(2048)
                    .setCertificateSubject(new X500Principal(
                            "CN=Prism Send, O=Prism"))
                    .setCertificateSerialNumber(new BigInteger(64,
                            new SecureRandom()))
                    .setCertificateNotBefore(from.getTime())
                    .setCertificateNotAfter(to.getTime())
                    .setDigests(KeyProperties.DIGEST_SHA256,
                            KeyProperties.DIGEST_SHA384,
                            KeyProperties.DIGEST_SHA512)
                    .setSignaturePaddings(
                            KeyProperties.SIGNATURE_PADDING_RSA_PKCS1)
                    .build());
            gen.generateKeyPair();
        }
        keyStore = ks;
        return ks;
    }

    private String certFingerprint() throws Exception {
        java.security.cert.Certificate cert = identity().getCertificate(KEY_ALIAS);
        return LocalSend.fingerprint(cert.getEncoded());
    }

    /** Plain-HTTP mode has no certificate: a random fingerprint, kept. */
    private String httpFingerprint() {
        String fp = Db.get(ctx).setting("send.httpFingerprint", "");
        if (fp.isEmpty()) {
            byte[] raw = new byte[32];
            new SecureRandom().nextBytes(raw);
            fp = LocalSend.fingerprint(raw);
            Db.get(ctx).putSetting("send.httpFingerprint", fp);
        }
        return fp;
    }

    /** Key manager that only ever offers our Send certificate. */
    private X509KeyManager keyManager() throws Exception {
        final KeyStore ks = identity();
        final PrivateKey key = (PrivateKey) ks.getKey(KEY_ALIAS, null);
        final X509Certificate cert =
                (X509Certificate) ks.getCertificate(KEY_ALIAS);
        return new X509KeyManager() {
            @Override public String[] getClientAliases(String t, Principal[] i) {
                return new String[]{KEY_ALIAS};
            }
            @Override public String chooseClientAlias(String[] t, Principal[] i,
                                                      Socket s) {
                return KEY_ALIAS;
            }
            @Override public String[] getServerAliases(String t, Principal[] i) {
                return new String[]{KEY_ALIAS};
            }
            @Override public String chooseServerAlias(String t, Principal[] i,
                                                      Socket s) {
                return KEY_ALIAS;
            }
            @Override public X509Certificate[] getCertificateChain(String a) {
                return new X509Certificate[]{cert};
            }
            @Override public PrivateKey getPrivateKey(String a) { return key; }
        };
    }

    /** Accepts peer certificates per protocol; captures the fingerprint,
     *  and refuses a different one when the device is pinned. */
    private static final class CapturingTrust implements X509TrustManager {
        final String pinned;
        volatile String peerFingerprint;
        CapturingTrust(String pinned) { this.pinned = pinned; }
        @Override public void checkClientTrusted(X509Certificate[] chain,
                                                 String auth) {}
        @Override public void checkServerTrusted(X509Certificate[] chain,
                                                 String auth)
                throws CertificateException {
            if (chain == null || chain.length == 0)
                throw new CertificateException("no certificate");
            try {
                peerFingerprint = LocalSend.fingerprint(chain[0].getEncoded());
            } catch (Exception e) {
                throw new CertificateException(e);
            }
            if (pinned != null && !pinned.isEmpty()
                    && !pinned.equals(peerFingerprint))
                throw new CertificateException("identityChanged");
        }
        @Override public X509Certificate[] getAcceptedIssuers() {
            return new X509Certificate[0];
        }
    }

    private SSLContext sslContext(CapturingTrust trust) throws Exception {
        SSLContext sc = SSLContext.getInstance("TLS");
        sc.init(new KeyManager[]{keyManager()},
                new TrustManager[]{trust}, new SecureRandom());
        return sc;
    }

    // ------------------------------------------------------------- start
    public synchronized void start() {
        loadConfig();
        loadHistory();
        if (running) {
            announceSoon();
            emitStatus();
            return;
        }
        problem = null;
        detail = null;
        try {
            fingerprint = https ? certFingerprint() : httpFingerprint();
        } catch (Exception e) {
            problem = "startFailed";
            detail = String.valueOf(e.getMessage());
            emitStatus();
            return;
        }
        ifaces = interfaces();
        // Bind the usual port, or one of the next ten (upstream bind_port).
        ServerSocket bound = null;
        int boundPort = port;
        Exception lastError = null;
        for (int p = port; p < port + 11 && p <= 65535; p++) {
            try {
                bound = openServerSocket(p);
                boundPort = p;
                break;
            } catch (Exception e) {
                lastError = e;
            }
        }
        if (bound == null) {
            problem = "portBusy";
            detail = lastError == null ? "" : String.valueOf(lastError.getMessage());
            emitStatus();
            return;
        }
        serverSocket = bound;
        otherPort = boundPort != port;
        port = boundPort;
        running = true;
        if (ifaces.isEmpty()) problem = "noNetwork";
        acquireMulticastLock();
        serverThread = daemon("prism-send-server", new Runnable() {
            @Override public void run() { serveLoop(); }
        });
        discoveryThread = daemon("prism-send-discovery", new Runnable() {
            @Override public void run() { discoveryLoop(); }
        });
        tickThread = daemon("prism-send-tick", new Runnable() {
            @Override public void run() { tickLoop(); }
        });
        emitStatus();
        emitDevices();
    }

    private ServerSocket openServerSocket(int p) throws Exception {
        ServerSocket ss;
        if (https) {
            SSLServerSocketFactory factory =
                    sslContext(new CapturingTrust(null)).getServerSocketFactory();
            ss = factory.createServerSocket();
            SSLServerSocket ssl = (SSLServerSocket) ss;
            ssl.setWantClientAuth(true); // peer cert proves identity, optional
            ssl.setNeedClientAuth(false);
        } else {
            ss = new ServerSocket();
        }
        ss.setReuseAddress(true);
        ss.bind(new InetSocketAddress(p), 50);
        return ss;
    }

    public synchronized void stop() {
        if (!running) return;
        running = false;
        // Cancel transfers, decline a pending request (upstream stop()).
        List<Transfer> active = transfers();
        for (Transfer t : active)
            if (t.state.isActive()) cancelTransfer(t.id);
        Incoming inc = incoming;
        if (inc != null) {
            inc.cancelled.set(true);
            if (inc.decision == null) {
                inc.decision = Boolean.FALSE;
                inc.decide.countDown();
            }
            removeUnfinished(inc);
            incoming = null;
        }
        closeQuiet(serverSocket);
        closeQuiet(discoverySocket);
        serverSocket = null;
        discoverySocket = null;
        multicastJoined = false;
        synchronized (devices) { devices.clear(); }
        releaseMulticastLock();
        emitStatus();
        emitDevices();
    }

    /** Apply changed settings while running; restart when port/https change. */
    public synchronized void applySettings() {
        int oldPort = port;
        boolean oldHttps = https;
        loadConfig();
        if (!running) return;
        if (oldHttps != https || (settings.sendPort() != oldPort && !otherPort)) {
            stop();
            start();
            return;
        }
        port = oldPort;
        refreshFavourites();
        emitStatus();
        emitDevices();
        announceSoon();
    }

    private Thread daemon(String name, Runnable r) {
        Thread t = new Thread(r, name);
        t.setDaemon(true);
        t.start();
        return t;
    }

    private void acquireMulticastLock() {
        try {
            WifiManager wifi = (WifiManager) ctx.getApplicationContext()
                    .getSystemService(Context.WIFI_SERVICE);
            if (wifi != null) {
                multicastLock = wifi.createMulticastLock("prism-send");
                multicastLock.setReferenceCounted(false);
                multicastLock.acquire();
            }
        } catch (Exception ignored) {}
    }

    private void releaseMulticastLock() {
        try {
            if (multicastLock != null && multicastLock.isHeld())
                multicastLock.release();
        } catch (Exception ignored) {}
        multicastLock = null;
    }

    // --------------------------------------------------------- interfaces
    private List<Iface> interfaces() {
        List<Iface> out = new ArrayList<>();
        try {
            Enumeration<NetworkInterface> nis =
                    NetworkInterface.getNetworkInterfaces();
            while (nis != null && nis.hasMoreElements()) {
                NetworkInterface ni = nis.nextElement();
                if (!ni.isUp() || ni.isLoopback()) continue;
                for (InterfaceAddress ia : ni.getInterfaceAddresses()) {
                    InetAddress addr = ia.getAddress();
                    if (!(addr instanceof Inet4Address)) continue;
                    String ip = addr.getHostAddress();
                    if (!LocalSend.usableAddress(ip)) continue;
                    Iface i = new Iface();
                    i.name = ni.getName();
                    i.ip = ip;
                    i.prefix = ia.getNetworkPrefixLength();
                    i.rank = rankOf(ni.getName(), ip);
                    out.add(i);
                }
            }
        } catch (Exception ignored) {}
        Collections.sort(out, new Comparator<Iface>() {
            @Override public int compare(Iface a, Iface b) {
                return Integer.compare(b.rank, a.rank);
            }
        });
        return out;
    }

    private static int rankOf(String name, String ip) {
        String n = name.toLowerCase(Locale.ROOT);
        int kind;
        if (n.contains("wlan") || n.contains("wifi")) kind = 4;
        else if (n.contains("eth") || n.startsWith("en")) kind = 4;
        else if (n.contains("tun") || n.contains("tap") || n.contains("vpn"))
            kind = 2;
        else if (n.contains("veth") || n.contains("docker")
                || n.contains("bridge") || n.contains("virbr")) kind = 1;
        else kind = 3;
        boolean priv = ip.startsWith("192.168.") || ip.startsWith("10.");
        if (!priv && ip.startsWith("172.")) {
            int dot = ip.indexOf('.', 4);
            if (dot > 4) {
                try {
                    int second = Integer.parseInt(ip.substring(4, dot));
                    priv = second >= 16 && second <= 31;
                } catch (NumberFormatException ignored) {}
            }
        }
        return kind * 2 + (priv ? 1 : 0);
    }

    private LocalSend.DeviceInfo ourInfo(Boolean announce) {
        return LocalSend.ourInfo(alias, fingerprint, port, https, announce);
    }

    // ---------------------------------------------------------- discovery
    private void discoveryLoop() {
        openDiscoverySocket();
        long[] delays = {100, 400, 1500};
        for (long d : delays) {
            if (!running) return;
            sleep(d);
            announce();
        }
        sleep(2500);
        if (running && devices().isEmpty()) scan();
        long lastAnnounce = System.currentTimeMillis();
        long lastCheck = System.currentTimeMillis();
        while (running) {
            sleep(1000);
            long now = System.currentTimeMillis();
            if (now - lastAnnounce >= 20_000) {
                lastAnnounce = now;
                announce();
            }
            if (now - lastCheck >= 5_000) {
                lastCheck = now;
                forgetStale();
                List<Iface> nowIfaces = interfaces();
                if (!sameIfaces(nowIfaces)) {
                    ifaces = nowIfaces;
                    if (ifaces.isEmpty()) problem = "noNetwork";
                    else if ("noNetwork".equals(problem)) problem = null;
                    openDiscoverySocket();
                    announce();
                    emitStatus();
                }
            }
        }
    }

    private boolean sameIfaces(List<Iface> other) {
        if (other.size() != ifaces.size()) return false;
        for (int i = 0; i < other.size(); i++)
            if (!other.get(i).ip.equals(ifaces.get(i).ip)) return false;
        return true;
    }

    private synchronized void openDiscoverySocket() {
        if (discoverySocket != null && !discoverySocket.isClosed()) {
            joinGroups(discoverySocket);
            return;
        }
        try {
            MulticastSocket socket = new MulticastSocket(null);
            socket.setReuseAddress(true);
            socket.bind(new InetSocketAddress(LocalSend.DEFAULT_PORT));
            socket.setLoopbackMode(false);
            discoverySocket = socket;
            joinGroups(socket);
            daemon("prism-send-announce-rx", new Runnable() {
                @Override public void run() { receiveAnnouncements(socket); }
            });
        } catch (Exception e) {
            multicastJoined = false;
        }
    }

    private void joinGroups(MulticastSocket socket) {
        boolean any = false;
        try {
            InetAddress group = InetAddress.getByName(LocalSend.MULTICAST_GROUP);
            for (Iface i : ifaces) {
                try {
                    NetworkInterface ni = NetworkInterface.getByInetAddress(
                            InetAddress.getByName(i.ip));
                    if (ni != null) {
                        socket.joinGroup(new InetSocketAddress(group,
                                LocalSend.DEFAULT_PORT), ni);
                        any = true;
                    }
                } catch (Exception ignored) {}
            }
            if (!any) {
                try { socket.joinGroup(group); any = true; }
                catch (Exception ignored) {}
            }
        } catch (Exception ignored) {}
        if (any != multicastJoined) {
            multicastJoined = any;
            emitStatus();
        }
    }

    private void receiveAnnouncements(MulticastSocket socket) {
        byte[] buf = new byte[64 * 1024];
        while (running && !socket.isClosed()) {
            DatagramPacket packet = new DatagramPacket(buf, buf.length);
            try {
                socket.receive(packet);
            } catch (Exception e) {
                if (!running || socket.isClosed()) return;
                sleep(50);
                continue;
            }
            String json = new String(packet.getData(), packet.getOffset(),
                    packet.getLength(), StandardCharsets.UTF_8);
            LocalSend.DeviceInfo info;
            try {
                info = LocalSend.parseDeviceInfo(json);
            } catch (Exception e) {
                continue;
            }
            if (info.fingerprint == null || info.fingerprint.isEmpty()
                    || info.fingerprint.equals(fingerprint)) continue;
            String ip = packet.getAddress().getHostAddress();
            int devPort = info.port == null ? LocalSend.DEFAULT_PORT : info.port;
            Device d = deviceFrom(info, ip, devPort, info.https(), null, false);
            if (!info.wantsAnswer()) {
                heardOf(d);
            } else {
                upsertDevice(d);
                long now = System.currentTimeMillis();
                Long last = answeredAt.get(ip);
                if (last == null || now - last >= 2000) {
                    answeredAt.put(ip, now);
                    final Device target = d;
                    io.execute(new Runnable() {
                        @Override public void run() { answer(target); }
                    });
                }
            }
        }
    }

    /** Introduce us to a device that announced itself (upstream answer()). */
    private void answer(Device d) {
        try {
            RegisterResult r = register(d.https, d.ip, d.port, 4000);
            upsertDevice(deviceFrom(r.info, d.ip, d.port, d.https,
                    r.peerFingerprint, false));
        } catch (Exception e) {
            announce(false);
        }
    }

    /** Ask a device that only said who it is to prove it by certificate. */
    private void askForProof(final Device d) {
        long now = System.currentTimeMillis();
        Long last = askedAt.get(d.ip);
        if (last != null && now - last < 2000) return;
        askedAt.put(d.ip, now);
        io.execute(new Runnable() {
            @Override public void run() {
                try {
                    RegisterResult r = register(true, d.ip, d.port, 4000);
                    if (r.peerFingerprint != null)
                        upsertDevice(deviceFrom(r.info, d.ip, d.port, true,
                                r.peerFingerprint, false));
                } catch (Exception ignored) {}
            }
        });
    }

    private void announceSoon() {
        io.execute(new Runnable() {
            @Override public void run() { announce(); }
        });
    }

    private void announce() { announce(true); }

    /**
     * Multicast announcement on every real interface, plus a broadcast
     * copy (subnet broadcast + 255.255.255.255) for networks that drop
     * multicast — the LocalSend fallback.
     */
    private void announce(boolean announce) {
        if (!running) return;
        byte[] body = LocalSend.encodeDeviceInfo(ourInfo(announce), true)
                .getBytes(StandardCharsets.UTF_8);
        int sent = 0;
        for (Iface i : ifaces) {
            if (sent >= 6) break;
            try {
                MulticastSocket socket = new MulticastSocket(
                        new InetSocketAddress(InetAddress.getByName(i.ip), 0));
                try {
                    socket.setBroadcast(true);
                    socket.setTimeToLive(1);
                    NetworkInterface ni = NetworkInterface.getByInetAddress(
                            InetAddress.getByName(i.ip));
                    if (ni != null) socket.setNetworkInterface(ni);
                    DatagramPacket packet = new DatagramPacket(body, body.length,
                            InetAddress.getByName(LocalSend.MULTICAST_GROUP),
                            LocalSend.DEFAULT_PORT);
                    socket.send(packet);
                    // Broadcast fallback on the same socket.
                    String broadcast = broadcastOf(i.ip, i.prefix);
                    socket.send(new DatagramPacket(body, body.length,
                            InetAddress.getByName(broadcast),
                            LocalSend.DEFAULT_PORT));
                    socket.send(new DatagramPacket(body, body.length,
                            InetAddress.getByName("255.255.255.255"),
                            LocalSend.DEFAULT_PORT));
                    sent++;
                } finally {
                    socket.close();
                }
            } catch (Exception ignored) {}
        }
        if (sent == 0) {
            try {
                MulticastSocket socket = new MulticastSocket();
                socket.setBroadcast(true);
                socket.setTimeToLive(1);
                socket.send(new DatagramPacket(body, body.length,
                        InetAddress.getByName(LocalSend.MULTICAST_GROUP),
                        LocalSend.DEFAULT_PORT));
                socket.send(new DatagramPacket(body, body.length,
                        InetAddress.getByName("255.255.255.255"),
                        LocalSend.DEFAULT_PORT));
                socket.close();
            } catch (Exception ignored) {}
        }
    }

    static String broadcastOf(String ip, int prefix) {
        int p = Math.max(0, Math.min(32, prefix));
        long addr = LocalSend.ipv4ToLong(ip);
        long mask = p == 0 ? 0 : (0xffffffffL << (32 - p)) & 0xffffffffL;
        return LocalSend.longToIpv4((addr & mask) | (~mask & 0xffffffffL));
    }

    /** Announce again and scan the network (upstream refresh()). */
    public void refresh() {
        if (!running) return;
        io.execute(new Runnable() {
            @Override public void run() {
                ifaces = interfaces();
                openDiscoverySocket();
                announce();
                scan();
            }
        });
    }

    /** Ask every address of the own network (blocked announcements). */
    private void scan() {
        if (!running || scanning) return;
        scanning = true;
        emitStatus();
        try {
            Set<String> targetSet = new LinkedHashSet<>();
            int used = 0;
            for (Iface i : ifaces) {
                if (i.rank < 6) continue; // wifi/cable/other real networks
                if (++used > 2) break;
                targetSet.addAll(LocalSend.neighbours(i.ip, i.prefix));
            }
            List<String> targets = new ArrayList<>(targetSet);
            ExecutorService pool = Executors.newFixedThreadPool(64);
            final CountDownLatch done = new CountDownLatch(targets.size());
            for (final String ip : targets) {
                pool.execute(new Runnable() {
                    @Override public void run() {
                        try {
                            if (!running) return;
                            RegisterResult r = register(true, ip,
                                    LocalSend.DEFAULT_PORT, 1500);
                            int devPort = r.info.port == null
                                    ? LocalSend.DEFAULT_PORT : r.info.port;
                            upsertDevice(deviceFrom(r.info, ip, devPort, true,
                                    r.peerFingerprint, false));
                        } catch (Exception ignored) {
                        } finally {
                            done.countDown();
                        }
                    }
                });
            }
            pool.shutdown();
            if (!done.await(30, TimeUnit.SECONDS)) pool.shutdownNow();
        } catch (Exception ignored) {
        } finally {
            scanning = false;
            emitStatus();
        }
    }

    private void forgetStale() {
        long cutoff = System.currentTimeMillis() - LocalSend.FORGET_AFTER_MS;
        boolean removed = false;
        synchronized (devices) {
            Iterator<Device> it = devices.values().iterator();
            while (it.hasNext()) {
                Device d = it.next();
                if (!d.manual && d.lastSeen < cutoff) {
                    it.remove();
                    removed = true;
                }
            }
        }
        if (removed) emitDevices();
    }

    // ------------------------------------------------------------ devices
    private Device deviceFrom(LocalSend.DeviceInfo info, String ip, int devPort,
                              boolean devHttps, String proven, boolean manual) {
        Device d = new Device();
        d.verified = proven != null;
        d.fingerprint = proven != null ? proven
                : (info.fingerprint == null ? "" : info.fingerprint);
        d.id = d.fingerprint.isEmpty() ? ip + ":" + devPort : d.fingerprint;
        String clean = LocalSend.cleanAlias(info.alias);
        d.alias = clean.isEmpty() ? ip : clean;
        d.model = info.deviceModel == null || info.deviceModel.trim().isEmpty()
                ? null : info.deviceModel;
        d.deviceType = info.deviceType == null ? "desktop" : info.deviceType;
        d.ip = ip;
        d.port = devPort;
        d.https = devHttps;
        d.prism = info.isPrism();
        d.manual = manual;
        d.lastSeen = System.currentTimeMillis();
        d.favourite = isFavourite(d);
        return d;
    }

    private Device upsertDevice(Device d) {
        if (d.fingerprint.equals(fingerprint)) return d;
        boolean changed;
        Device result;
        synchronized (devices) {
            Device old = devices.get(d.id);
            // Anyone can claim a fingerprint; once a certificate proved it,
            // only another proof moves the device (upstream).
            if (old != null && old.verified && !d.verified
                    && (!old.ip.equals(d.ip) || old.port != d.port
                        || old.https != d.https)) {
                old.lastSeen = System.currentTimeMillis();
                return old;
            }
            if (old != null) {
                d.manual |= old.manual;
                d.verified |= old.verified;
                if (d.model == null) d.model = old.model;
            }
            d.favourite = isFavourite(d);
            String addrKey = d.ip + ":" + d.port;
            if (!d.id.equals(addrKey)) {
                Device byAddr = devices.remove(addrKey);
                if (byAddr != null) d.manual |= byAddr.manual;
            }
            changed = old == null || !old.alias.equals(d.alias)
                    || !old.ip.equals(d.ip) || old.port != d.port
                    || old.prism != d.prism || old.https != d.https
                    || old.favourite != d.favourite;
            devices.put(d.id, d);
            result = d;
        }
        if (changed) emitDevices();
        return result;
    }

    private Device heardOf(Device d) {
        Device known = upsertDevice(d);
        boolean proven = known.verified && known.ip.equals(d.ip)
                && known.port == d.port;
        if (d.https && !d.verified && !proven) askForProof(d);
        return known;
    }

    /** Add a device by address; error code or null (upstream add_device). */
    public String addDevice(String address) {
        if (!running) return "notRunning";
        String[] parsed = LocalSend.parseAddress(address);
        if (parsed == null) return "badAddress";
        String ip = parsed[0];
        int devPort = Integer.parseInt(parsed[1]);
        String last = "unreachable";
        for (boolean useHttps : new boolean[]{true, false}) {
            try {
                RegisterResult r = register(useHttps, ip, devPort, 4000);
                Device d = deviceFrom(r.info, ip, devPort, useHttps,
                        r.peerFingerprint, true);
                if (d.fingerprint.equals(fingerprint)) return "itsMe";
                upsertDevice(d);
                return null;
            } catch (SendException e) {
                last = e.code;
            } catch (Exception e) {
                last = "unreachable";
            }
        }
        return last;
    }

    public void removeDevice(String id) {
        synchronized (devices) { devices.remove(id); }
        emitDevices();
    }

    // ---------------------------------------------------------- favourites
    private List<Map<String, Object>> favourites() {
        List<Map<String, Object>> cached = cachedFavourites;
        if (cached != null) return copyFavourites(cached);
        List<Map<String, Object>> out = new ArrayList<>();
        try {
            Object v = Json.parse(Db.get(ctx).setting("send.favourites", "[]"));
            if (v instanceof List)
                for (Object o : (List<?>) v) {
                    Map<String, Object> m = Json.obj(o);
                    if (m != null) out.add(m);
                }
        } catch (Exception ignored) {}
        cachedFavourites = Collections.unmodifiableList(copyFavourites(out));
        return out;
    }

    private static List<Map<String, Object>> copyFavourites(
            List<Map<String, Object>> in) {
        List<Map<String, Object>> out = new ArrayList<>(in.size());
        for (Map<String, Object> m : in)
            out.add(new LinkedHashMap<>(m));
        return out;
    }

    private boolean isFavourite(Device d) {
        if (!d.verified || d.fingerprint.isEmpty()) return false;
        for (Map<String, Object> f : favourites())
            if (d.fingerprint.equals(Json.str(f, "fingerprint", "")))
                return true;
        return false;
    }

    public boolean isFavouriteFingerprint(String fp) {
        for (Map<String, Object> f : favourites())
            if (fp != null && fp.equals(Json.str(f, "fingerprint", "")))
                return true;
        return false;
    }

    /** Accept-without-asking on/off; error code or null. */
    public String setFavourite(String fp, String alias, boolean on) {
        if (fp == null || fp.isEmpty()) return "noFingerprint";
        List<Map<String, Object>> favs = favourites();
        Iterator<Map<String, Object>> it = favs.iterator();
        while (it.hasNext())
            if (fp.equals(Json.str(it.next(), "fingerprint", ""))) it.remove();
        if (on) {
            Map<String, Object> f = new LinkedHashMap<>();
            f.put("fingerprint", fp);
            f.put("alias", alias == null ? "" : alias);
            favs.add(f);
        }
        Db.get(ctx).putSetting("send.favourites", Json.write(favs));
        cachedFavourites = Collections.unmodifiableList(copyFavourites(favs));
        refreshFavourites();
        emitDevices();
        return null;
    }

    private void refreshFavourites() {
        synchronized (devices) {
            for (Device d : devices.values()) d.favourite = isFavourite(d);
        }
    }

    public List<Map<String, Object>> favouriteList() { return favourites(); }

    // ------------------------------------------------------------- client
    static final class SendException extends Exception {
        final String code;
        SendException(String code) { super(code); this.code = code; }
    }

    private static final class RegisterResult {
        LocalSend.DeviceInfo info;
        String peerFingerprint;
    }

    private static final class Conn {
        HttpURLConnection http;
        CapturingTrust trust;
    }

    private Conn openConn(boolean useHttps, String ip, int devPort, String path,
                          String pinnedFingerprint) throws Exception {
        String url = (useHttps ? "https" : "http") + "://" + ip + ":"
                + devPort + path;
        HttpURLConnection c = (HttpURLConnection) new URL(url)
                .openConnection(Proxy.NO_PROXY); // LAN: never through a proxy
        c.setConnectTimeout(4000);
        c.setReadTimeout(15000);
        c.setInstanceFollowRedirects(false);
        c.setRequestProperty("User-Agent", "Prism/1.0.0 (Android)");
        Conn conn = new Conn();
        conn.http = c;
        if (useHttps && c instanceof HttpsURLConnection) {
            conn.trust = new CapturingTrust(pinnedFingerprint);
            HttpsURLConnection hc = (HttpsURLConnection) c;
            hc.setSSLSocketFactory(sslContext(conn.trust).getSocketFactory());
            hc.setHostnameVerifier(new HostnameVerifier() {
                @Override public boolean verify(String host, SSLSession session) {
                    return true; // identity is the fingerprint, checked above
                }
            });
        }
        return conn;
    }

    private static String netError(Exception e) {
        String msg = String.valueOf(e.getMessage());
        if (msg.contains("identityChanged")) return "identityChanged";
        if (e instanceof SocketTimeoutException) return "timeout";
        if (e instanceof ConnectException
                || e instanceof UnknownHostException
                || e instanceof NoRouteToHostException) return "unreachable";
        Throwable cause = e.getCause();
        while (cause != null) {
            if (String.valueOf(cause.getMessage()).contains("identityChanged"))
                return "identityChanged";
            cause = cause.getCause();
        }
        return "connectionLost";
    }

    private RegisterResult register(boolean useHttps, String ip, int devPort,
                                    int timeoutMs) throws Exception {
        Conn conn = openConn(useHttps, ip, devPort,
                LocalSend.API + "/register", null);
        HttpURLConnection c = conn.http;
        c.setRequestMethod("POST");
        c.setDoOutput(true);
        c.setConnectTimeout(timeoutMs);
        c.setReadTimeout(timeoutMs);
        c.setRequestProperty("Content-Type", "application/json");
        byte[] body = LocalSend.encodeDeviceInfo(ourInfo(null), true)
                .getBytes(StandardCharsets.UTF_8);
        c.setFixedLengthStreamingMode(body.length);
        try {
            try (OutputStream out = c.getOutputStream()) { out.write(body); }
            int code = c.getResponseCode();
            if (code < 200 || code >= 300)
                throw new SendException("notCompatible");
            String text = new String(readAll(c.getInputStream(), 1 << 20),
                    StandardCharsets.UTF_8);
            RegisterResult r = new RegisterResult();
            try {
                r.info = LocalSend.parseDeviceInfo(text);
            } catch (Exception e) {
                throw new SendException("notCompatible");
            }
            r.peerFingerprint = conn.trust == null ? null
                    : conn.trust.peerFingerprint;
            return r;
        } finally {
            c.disconnect();
        }
    }

    private void postCancel(Device dev, String sessionId) {
        HttpURLConnection c = null;
        try {
            String path = LocalSend.API + "/cancel"
                    + (sessionId == null ? ""
                       : "?sessionId=" + URLEncoder.encode(sessionId, "UTF-8"));
            Conn conn = openConn(dev.https, dev.ip, dev.port, path,
                    dev.verified ? dev.fingerprint : null);
            c = conn.http;
            c.setRequestMethod("POST");
            c.setConnectTimeout(3000);
            c.setReadTimeout(3000);
            c.setFixedLengthStreamingMode(0);
            c.getResponseCode();
        } catch (Exception ignored) {
        } finally {
            if (c != null) c.disconnect();
        }
    }

    // ------------------------------------------------------------ sending
    /** Send items to each device; returns transfer ids (upstream send()). */
    public List<String> send(List<String> deviceIds, List<OutItem> items)
            throws SendException {
        if (items == null || items.isEmpty())
            throw new SendException("nothingToSend");
        if (!running) throw new SendException("notRunning");
        List<Device> targets = new ArrayList<>();
        synchronized (devices) {
            for (String id : deviceIds) {
                Device d = devices.get(id);
                if (d != null) targets.add(d);
            }
        }
        if (targets.isEmpty()) throw new SendException("noDevice");
        List<String> ids = new ArrayList<>();
        for (final Device dev : targets) {
            final Transfer t = new Transfer();
            t.id = UUID.randomUUID().toString();
            t.direction = "out";
            t.device = dev;
            t.target = dev;
            t.startedAt = System.currentTimeMillis();
            if (items.size() == 1 && items.get(0).text != null)
                t.text = items.get(0).text;
            synchronized (transfers) { transfers.put(t.id, t); }
            ids.add(t.id);
            emitTransfer(t);
            final List<OutItem> copy = new ArrayList<>(items);
            io.execute(new Runnable() {
                @Override public void run() { runOutgoing(t, dev, copy); }
            });
        }
        SendForegroundService.start(ctx);
        return ids;
    }

    private List<OutFile> collect(List<OutItem> items) throws SendException {
        List<OutFile> out = new ArrayList<>();
        for (OutItem item : items) {
            if (item.text != null) {
                OutFile f = new OutFile();
                f.id = UUID.randomUUID().toString();
                f.name = "Text.txt";
                f.mime = "text/plain";
                f.text = item.text;
                f.size = item.text.getBytes(StandardCharsets.UTF_8).length;
                out.add(f);
            } else if (item.tree) {
                String rootName = displayName(item.uri, true);
                walkTree(item.uri,
                        DocumentsContract.getTreeDocumentId(item.uri),
                        rootName, out);
            } else if (item.uri != null) {
                out.add(outFile(item.uri, displayName(item.uri, false)));
            }
            if (out.size() > LocalSend.MAX_FILES)
                throw new SendException("tooManyFiles");
        }
        if (out.isEmpty()) throw new SendException("nothingToSend");
        return out;
    }

    private void walkTree(Uri treeUri, String docId, String rel,
                          List<OutFile> out) throws SendException {
        Uri children = DocumentsContract.buildChildDocumentsUriUsingTree(
                treeUri, docId);
        List<String[]> rows = new ArrayList<>(); // id, name, mime
        try (Cursor c = ctx.getContentResolver().query(children,
                new String[]{DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                        DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                        DocumentsContract.Document.COLUMN_MIME_TYPE},
                null, null, null)) {
            if (c != null) while (c.moveToNext())
                rows.add(new String[]{c.getString(0), c.getString(1),
                        c.getString(2)});
        } catch (Exception e) {
            throw new SendException("readFailed");
        }
        Collections.sort(rows, new Comparator<String[]>() {
            @Override public int compare(String[] a, String[] b) {
                return String.valueOf(a[1]).compareTo(String.valueOf(b[1]));
            }
        });
        for (String[] row : rows) {
            String name = rel + "/" + row[1];
            if (DocumentsContract.Document.MIME_TYPE_DIR.equals(row[2])) {
                walkTree(treeUri, row[0], name, out);
            } else {
                Uri doc = DocumentsContract.buildDocumentUriUsingTree(
                        treeUri, row[0]);
                out.add(outFile(doc, name));
            }
            if (out.size() > LocalSend.MAX_FILES)
                throw new SendException("tooManyFiles");
        }
    }

    private OutFile outFile(Uri uri, String name) throws SendException {
        OutFile f = new OutFile();
        f.id = UUID.randomUUID().toString();
        f.uri = uri;
        f.name = name;
        String mime = ctx.getContentResolver().getType(uri);
        f.mime = mime == null ? Storage.mimeOf(name) : mime;
        long size = -1;
        long modified = 0;
        try (Cursor c = ctx.getContentResolver().query(uri,
                new String[]{OpenableColumns.SIZE,
                        DocumentsContract.Document.COLUMN_LAST_MODIFIED},
                null, null, null)) {
            if (c != null && c.moveToFirst()) {
                if (!c.isNull(0)) size = c.getLong(0);
                if (c.getColumnCount() > 1 && !c.isNull(1))
                    modified = c.getLong(1);
            }
        } catch (Exception ignored) {}
        if (size < 0) size = Storage.length(ctx, uri.toString());
        if (size < 0) throw new SendException("fileMissing");
        f.size = size;
        if (modified > 0) {
            SimpleDateFormat fmt = new SimpleDateFormat(
                    "yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US);
            fmt.setTimeZone(TimeZone.getTimeZone("UTC"));
            f.modified = fmt.format(new Date(modified));
        }
        return f;
    }

    private String displayName(Uri uri, boolean tree) {
        String name = null;
        try (Cursor c = ctx.getContentResolver().query(uri,
                new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (c != null && c.moveToFirst()) name = c.getString(0);
        } catch (Exception ignored) {}
        if (name == null || name.isEmpty()) {
            String docId = tree
                    ? DocumentsContract.getTreeDocumentId(uri)
                    : uri.getLastPathSegment();
            if (docId != null) {
                int slash = Math.max(docId.lastIndexOf('/'),
                        docId.lastIndexOf(':'));
                name = slash >= 0 ? docId.substring(slash + 1) : docId;
            }
        }
        return name == null || name.isEmpty() ? "file" : name;
    }

    private void runOutgoing(final Transfer t, final Device dev,
                             List<OutItem> items) {
        List<OutFile> files;
        try {
            files = collect(items);
        } catch (SendException e) {
            finish(t, LocalSend.State.FAILED, e.code);
            return;
        }
        if (t.cancelled.get()) return;
        boolean onlyText = files.size() == 1 && files.get(0).text != null;
        long total = 0;
        for (OutFile f : files) {
            t.fileDone.put(f.id, new AtomicLong());
            total += f.size;
            if (t.files.size() < 300) {
                FileProgress fp = new FileProgress();
                fp.id = f.id;
                fp.name = f.name;
                fp.size = f.size;
                t.files.add(fp);
            }
        }
        t.fileCount = files.size();
        t.total = total;
        setState(t, LocalSend.State.WAITING);

        LocalSend.PrepareRequest request = new LocalSend.PrepareRequest();
        request.info = ourInfo(null);
        for (OutFile f : files) {
            LocalSend.FileDto dto = new LocalSend.FileDto();
            dto.id = f.id;
            dto.fileName = f.name;
            dto.size = f.size;
            dto.fileType = f.mime;
            dto.preview = onlyText ? f.text : null;
            dto.modified = f.modified;
            request.files.put(f.id, dto);
        }

        // Ask; a PIN may be needed (and may be wrong) — upstream loop.
        String pin = null;
        LocalSend.PrepareResponse accepted = null;
        while (accepted == null) {
            if (t.cancelled.get()) return;
            PrepareOutcome outcome = prepare(t, dev, request, pin);
            switch (outcome.kind) {
                case "accepted":
                    accepted = outcome.response;
                    break;
                case "finished": // message shown / nothing chosen
                    for (OutFile f : files) {
                        t.fileDone.get(f.id).set(f.size);
                        setFileState(t, f.id, "done", null);
                    }
                    t.doneCounter.set(t.total);
                    finish(t, LocalSend.State.DONE, null);
                    return;
                case "pin": {
                    boolean wrong = pin != null;
                    t.pinLatch = new CountDownLatch(1);
                    t.pinGiven = null;
                    setState(t, LocalSend.State.NEED_PIN);
                    for (Listener l : listeners)
                        l.onNeedPin(t.id, dev.alias, wrong);
                    boolean answered;
                    try {
                        answered = t.pinLatch.await(5, TimeUnit.MINUTES);
                    } catch (InterruptedException e) {
                        answered = false;
                    }
                    if (!answered || t.cancelled.get()
                            || t.pinGiven == null
                            || t.pinGiven.trim().isEmpty()) {
                        finish(t, LocalSend.State.CANCELLED, null);
                        return;
                    }
                    pin = t.pinGiven.trim();
                    setState(t, LocalSend.State.WAITING);
                    break;
                }
                case "declined":
                    finish(t, LocalSend.State.DECLINED, "declined");
                    return;
                case "busy":
                    finish(t, LocalSend.State.BUSY, "busy");
                    return;
                case "tooMany":
                    finish(t, LocalSend.State.FAILED, "tooManyRequests");
                    return;
                default:
                    finish(t, LocalSend.State.FAILED, outcome.kind);
                    return;
            }
        }

        boolean fast = dev.prism && settings.sendFast();
        t.fast = fast;
        t.remoteSession = accepted.sessionId;
        final List<OutFile> chosen = new ArrayList<>();
        long chosenTotal = 0;
        for (OutFile f : files) {
            if (accepted.files.containsKey(f.id)) {
                chosen.add(f);
                chosenTotal += f.size;
            } else {
                setFileState(t, f.id, "skipped", null);
            }
        }
        t.total = chosenTotal;
        setState(t, LocalSend.State.SENDING);

        int parallel = fast ? 3 : 2;
        ExecutorService pool = Executors.newFixedThreadPool(parallel);
        final List<String> failures =
                Collections.synchronizedList(new ArrayList<String>());
        final CountDownLatch done = new CountDownLatch(chosen.size());
        final LocalSend.PrepareResponse session = accepted;
        for (final OutFile f : chosen) {
            pool.execute(new Runnable() {
                @Override public void run() {
                    try {
                        setFileState(t, f.id, "moving", null);
                        String error = sendFile(t, dev, session.sessionId, f,
                                session.files.get(f.id), fast);
                        if (error == null) {
                            setFileState(t, f.id, "done", null);
                        } else {
                            setFileState(t, f.id, "failed", null);
                            failures.add(error);
                        }
                        emitTransfer(t);
                    } finally {
                        done.countDown();
                    }
                }
            });
        }
        pool.shutdown();
        try {
            done.await();
        } catch (InterruptedException e) {
            pool.shutdownNow();
            Thread.currentThread().interrupt();
        }
        if (t.cancelled.get()) return;
        if (failures.isEmpty()) {
            finish(t, LocalSend.State.DONE, null);
        } else if (failures.size() < chosen.size()) {
            finish(t, LocalSend.State.PARTIAL, failures.get(0));
        } else {
            postCancel(dev, session.sessionId);
            finish(t, LocalSend.State.FAILED, failures.get(0));
        }
    }

    private static final class PrepareOutcome {
        String kind; // accepted|finished|pin|declined|busy|tooMany|<error code>
        LocalSend.PrepareResponse response;
    }

    private PrepareOutcome prepare(Transfer t, Device dev,
                                   LocalSend.PrepareRequest request,
                                   String pin) {
        PrepareOutcome out = new PrepareOutcome();
        try {
            String path = LocalSend.API + "/prepare-upload"
                    + (pin == null ? ""
                       : "?pin=" + URLEncoder.encode(pin, "UTF-8"));
            Conn conn = openConn(dev.https, dev.ip, dev.port, path,
                    dev.https && dev.verified ? dev.fingerprint : null);
            HttpURLConnection c = conn.http;
            c.setRequestMethod("POST");
            c.setDoOutput(true);
            c.setReadTimeout(15 * 60 * 1000); // waits while its user decides
            c.setRequestProperty("Content-Type", "application/json");
            byte[] body = LocalSend.encodePrepare(request)
                    .getBytes(StandardCharsets.UTF_8);
            c.setFixedLengthStreamingMode(body.length);
            t.activeConns.add(c);
            try {
                try (OutputStream os = c.getOutputStream()) { os.write(body); }
                int code = c.getResponseCode();
                if (dev.https && dev.verified && conn.trust != null
                        && conn.trust.peerFingerprint != null
                        && !conn.trust.peerFingerprint.equals(dev.fingerprint)) {
                    out.kind = "identityChanged";
                    return out;
                }
                switch (code) {
                    case 200:
                        String text = new String(
                                readAll(c.getInputStream(), 1 << 20),
                                StandardCharsets.UTF_8);
                        try {
                            out.response =
                                    LocalSend.parsePrepareResponse(text);
                            out.kind = "accepted";
                        } catch (Exception e) {
                            out.kind = "notCompatible";
                        }
                        break;
                    case 204: out.kind = "finished"; break;
                    case 401: out.kind = "pin"; break;
                    case 403: out.kind = "declined"; break;
                    case 409: out.kind = "busy"; break;
                    case 429: out.kind = "tooMany"; break;
                    default: out.kind = "otherDeviceError"; break;
                }
                return out;
            } finally {
                t.activeConns.remove(c);
                c.disconnect();
            }
        } catch (Exception e) {
            out.kind = t.cancelled.get() ? "cancelled" : netError(e);
            return out;
        }
    }

    /** The PIN the other device asked for (null gives up). */
    public void providePin(String transferId, String pin) {
        Transfer t;
        synchronized (transfers) { t = transfers.get(transferId); }
        if (t == null) return;
        t.pinGiven = pin;
        CountDownLatch latch = t.pinLatch;
        if (latch != null) latch.countDown();
    }

    private String sendFile(final Transfer t, final Device dev,
                            final String session, final OutFile f,
                            final String token, boolean fast) {
        if (fast && f.size >= LocalSend.PARTS_FROM && f.uri != null) {
            List<long[]> ranges = LocalSend.partRanges(f.size);
            ExecutorService pool = Executors.newFixedThreadPool(
                    LocalSend.PARTS);
            final List<String> failures =
                    Collections.synchronizedList(new ArrayList<String>());
            final CountDownLatch done = new CountDownLatch(ranges.size());
            for (final long[] range : ranges) {
                pool.execute(new Runnable() {
                    @Override public void run() {
                        try {
                            String last = "connectionLost";
                            for (int attempt = 0; attempt < 3; attempt++) {
                                if (attempt > 0) sleep(500L * attempt);
                                String error = upload(t, dev, session, f, token,
                                        range[0], range[1], true);
                                if (error == null) { last = null; break; }
                                last = error;
                                if (t.cancelled.get()
                                        || error.equals("otherDeviceError")
                                        || error.equals("otherDiskFull"))
                                    break;
                            }
                            if (last != null) failures.add(last);
                        } finally {
                            done.countDown();
                        }
                    }
                });
            }
            pool.shutdown();
            try { done.await(); } catch (InterruptedException e) {
                pool.shutdownNow();
                Thread.currentThread().interrupt();
            }
            return failures.isEmpty() ? null : failures.get(0);
        }
        return upload(t, dev, session, f, token, 0, f.size, false);
    }

    /** One upload (whole file or one part); null on success, else a code. */
    private String upload(Transfer t, Device dev, String session, OutFile f,
                          String token, long offset, long length,
                          boolean part) {
        AtomicLong attempt = new AtomicLong();
        try {
            StringBuilder path = new StringBuilder(part
                    ? "/api/prism/v1/upload-part" : LocalSend.API + "/upload");
            path.append("?sessionId=").append(URLEncoder.encode(session, "UTF-8"));
            path.append("&fileId=").append(URLEncoder.encode(f.id, "UTF-8"));
            path.append("&token=").append(URLEncoder.encode(
                    token == null ? "" : token, "UTF-8"));
            if (part) {
                path.append("&offset=").append(offset);
                path.append("&length=").append(length);
            }
            Conn conn = openConn(dev.https, dev.ip, dev.port, path.toString(),
                    dev.https && dev.verified ? dev.fingerprint : null);
            HttpURLConnection c = conn.http;
            c.setRequestMethod("POST");
            c.setDoOutput(true);
            c.setReadTimeout(60_000);
            c.setRequestProperty("Content-Type", "application/octet-stream");
            c.setFixedLengthStreamingMode(length);
            t.activeConns.add(c);
            try {
                try (OutputStream os = new BufferedOutputStream(
                        c.getOutputStream(), 256 * 1024)) {
                    if (f.text != null) {
                        byte[] bytes = f.text.getBytes(StandardCharsets.UTF_8);
                        os.write(bytes);
                        countProgress(t, f, bytes.length, attempt);
                    } else {
                        InputStream in = openAt(f.uri, offset);
                        if (in == null) return "fileMissing";
                        try (InputStream input = new BufferedInputStream(in,
                                256 * 1024)) {
                            byte[] buf = new byte[256 * 1024];
                            long left = length;
                            while (left > 0) {
                                if (t.cancelled.get())
                                    throw new IOException("cancelled");
                                int n = input.read(buf, 0,
                                        (int) Math.min(buf.length, left));
                                if (n < 0) throw new IOException("readFailed");
                                os.write(buf, 0, n);
                                left -= n;
                                countProgress(t, f, n, attempt);
                            }
                        }
                    }
                }
                int code = c.getResponseCode();
                if (code >= 200 && code < 300) return null;
                rollbackProgress(t, f, attempt.get());
                return code == 507 ? "otherDiskFull" : "otherDeviceError";
            } finally {
                t.activeConns.remove(c);
                c.disconnect();
            }
        } catch (Exception e) {
            rollbackProgress(t, f, attempt.get());
            if (t.cancelled.get()) return "cancelled";
            String msg = String.valueOf(e.getMessage());
            if (msg.equals("readFailed")) return "readFailed";
            return netError(e);
        }
    }

    private InputStream openAt(Uri uri, long offset) {
        android.os.ParcelFileDescriptor pfd = null;
        try {
            if (offset == 0)
                return ctx.getContentResolver().openInputStream(uri);
            pfd = ctx.getContentResolver().openFileDescriptor(uri, "r");
            if (pfd == null) return null;
            java.nio.channels.FileChannel channel =
                    new FileInputStream(pfd.getFileDescriptor()).getChannel();
            channel.position(offset);
            final InputStream in = java.nio.channels.Channels
                    .newInputStream(channel);
            final android.os.ParcelFileDescriptor owned = pfd;
            pfd = null;
            return new FilterInputStream(in) {
                @Override public void close() throws IOException {
                    try { super.close(); } finally { owned.close(); }
                }
            };
        } catch (Exception e) {
            if (pfd != null) try { pfd.close(); } catch (Exception ignored) {}
            return null;
        }
    }

    private void countProgress(Transfer t, OutFile f, long n,
                               AtomicLong attempt) {
        attempt.addAndGet(n);
        AtomicLong perFile = t.fileDone.get(f.id);
        if (perFile != null) perFile.addAndGet(n);
        t.doneCounter.addAndGet(n);
    }

    private void rollbackProgress(Transfer t, OutFile f, long n) {
        if (n <= 0) return;
        AtomicLong perFile = t.fileDone.get(f.id);
        if (perFile != null)
            perFile.addAndGet(-Math.min(n, perFile.get()));
        t.doneCounter.addAndGet(-Math.min(n, t.doneCounter.get()));
    }

    /** Cancel a transfer in either direction (upstream cancel()). */
    public void cancelTransfer(String transferId) {
        Transfer t;
        synchronized (transfers) { t = transfers.get(transferId); }
        if (t == null || t.state.isOver()) return;
        t.cancelled.set(true);
        CountDownLatch latch = t.pinLatch;
        if (latch != null) latch.countDown();
        synchronized (t.activeConns) {
            for (HttpURLConnection c : t.activeConns) c.disconnect();
        }
        if ("in".equals(t.direction)) {
            Incoming inc = incoming;
            if (inc != null && inc.id.equals(transferId)) {
                inc.cancelled.set(true);
                if (inc.decision == null) {
                    inc.decision = Boolean.FALSE;
                    inc.decide.countDown();
                }
                removeUnfinished(inc);
                incoming = null;
            }
        } else {
            final Device dev = t.target;
            final String session = t.remoteSession;
            if (dev != null)
                io.execute(new Runnable() {
                    @Override public void run() { postCancel(dev, session); }
                });
        }
        finish(t, LocalSend.State.CANCELLED, null);
    }

    // ------------------------------------------------------------- server
    private void serveLoop() {
        while (running) {
            final Socket socket;
            try {
                socket = serverSocket.accept();
            } catch (Exception e) {
                if (!running) return;
                sleep(50);
                continue;
            }
            io.execute(new Runnable() {
                @Override public void run() { handleConnection(socket); }
            });
        }
    }

    private static final class HttpRequest {
        String method, path;
        Map<String, String> query = new LinkedHashMap<>();
        Map<String, String> headers = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        InputStream body;
        long contentLength = -1;
        boolean chunked;
    }

    private void handleConnection(Socket socket) {
        String peerIp = socket.getInetAddress() == null ? ""
                : socket.getInetAddress().getHostAddress();
        String peerFingerprint = null;
        try {
            socket.setTcpNoDelay(true);
            socket.setSoTimeout(60_000);
            if (socket instanceof SSLSocket) {
                SSLSocket ssl = (SSLSocket) socket;
                ssl.setSoTimeout(10_000);
                ssl.startHandshake();
                socket.setSoTimeout(60_000);
                try {
                    java.security.cert.Certificate[] certs =
                            ssl.getSession().getPeerCertificates();
                    if (certs.length > 0)
                        peerFingerprint = LocalSend.fingerprint(
                                certs[0].getEncoded());
                } catch (Exception ignored) {}
            }
            BufferedInputStream in = new BufferedInputStream(
                    socket.getInputStream(), 64 * 1024);
            OutputStream out = new BufferedOutputStream(socket.getOutputStream());
            HttpRequest req = readRequestHead(in);
            if (req == null) return;
            if ("100-continue".equalsIgnoreCase(req.headers.get("Expect"))) {
                out.write("HTTP/1.1 100 Continue\r\n\r\n"
                        .getBytes(StandardCharsets.UTF_8));
                out.flush();
            }
            route(req, peerIp, peerFingerprint, out);
            out.flush();
        } catch (Exception ignored) {
        } finally {
            closeQuiet(socket);
        }
    }

    private HttpRequest readRequestHead(BufferedInputStream in)
            throws IOException {
        // Request line + headers, capped (upstream body limit is 32 MiB).
        ByteArrayOutputStream head = new ByteArrayOutputStream();
        int state = 0;
        int b;
        while ((b = in.read()) >= 0) {
            head.write(b);
            if (head.size() > 64 * 1024) return null;
            if (state == 0 && b == '\r') state = 1;
            else if (state == 1 && b == '\n') state = 2;
            else if (state == 2 && b == '\r') state = 3;
            else if (state == 3 && b == '\n') break;
            else state = b == '\r' ? 1 : 0;
        }
        if (head.size() == 0) return null;
        String text = new String(head.toByteArray(), StandardCharsets.UTF_8);
        String[] lines = text.split("\r\n");
        if (lines.length == 0) return null;
        String[] first = lines[0].split(" ");
        if (first.length < 2) return null;
        HttpRequest req = new HttpRequest();
        req.method = first[0];
        String target = first[1];
        int q = target.indexOf('?');
        req.path = q >= 0 ? target.substring(0, q) : target;
        if (q >= 0)
            for (String pair : target.substring(q + 1).split("&")) {
                int eq = pair.indexOf('=');
                if (eq > 0)
                    req.query.put(URLDecoder.decode(pair.substring(0, eq),
                                    "UTF-8"),
                            URLDecoder.decode(pair.substring(eq + 1), "UTF-8"));
                else if (!pair.isEmpty())
                    req.query.put(URLDecoder.decode(pair, "UTF-8"), "");
            }
        for (int i = 1; i < lines.length; i++) {
            int colon = lines[i].indexOf(':');
            if (colon > 0)
                req.headers.put(lines[i].substring(0, colon).trim(),
                        lines[i].substring(colon + 1).trim());
        }
        String len = req.headers.get("Content-Length");
        if (len != null) {
            try { req.contentLength = Long.parseLong(len.trim()); }
            catch (NumberFormatException ignored) {}
        }
        String te = req.headers.get("Transfer-Encoding");
        req.chunked = te != null && te.toLowerCase(Locale.ROOT).contains("chunked");
        req.body = req.chunked ? new ChunkedInputStream(in) : in;
        return req;
    }

    /** Minimal chunked transfer decoding for upload bodies. */
    private static final class ChunkedInputStream extends InputStream {
        private final BufferedInputStream in;
        private long remaining;
        private boolean done;
        ChunkedInputStream(BufferedInputStream in) { this.in = in; }
        private boolean nextChunk() throws IOException {
            String line = readLine();
            if (line == null) { done = true; return false; }
            int semi = line.indexOf(';');
            if (semi >= 0) line = line.substring(0, semi);
            try {
                remaining = Long.parseLong(line.trim(), 16);
            } catch (NumberFormatException e) {
                done = true;
                return false;
            }
            if (remaining == 0) {
                // Trailer headers until an empty line.
                String trailer;
                while ((trailer = readLine()) != null && !trailer.isEmpty()) {}
                done = true;
                return false;
            }
            return true;
        }
        private String readLine() throws IOException {
            StringBuilder b = new StringBuilder();
            int c;
            boolean any = false;
            while ((c = in.read()) >= 0) {
                any = true;
                if (c == '\n') break;
                if (c != '\r') {
                    if (b.length() >= 8192)
                        throw new IOException("chunk line too long");
                    b.append((char) c);
                }
            }
            return any ? b.toString() : null;
        }
        @Override public int read() throws IOException {
            byte[] one = new byte[1];
            int n = read(one, 0, 1);
            return n < 0 ? -1 : one[0] & 0xff;
        }
        @Override public int read(byte[] buf, int off, int len)
                throws IOException {
            if (done) return -1;
            if (remaining == 0 && !nextChunk()) return -1;
            int n = in.read(buf, off, (int) Math.min(len, remaining));
            if (n < 0) { done = true; return -1; }
            remaining -= n;
            if (remaining == 0) {
                // Chunk-terminating CRLF.
                int c1 = in.read();
                if (c1 == '\r') in.read();
            }
            return n;
        }
    }

    private void route(HttpRequest req, String peerIp, String peerFp,
                       OutputStream out) throws IOException {
        String path = req.path;
        if (req.method.equals("GET")
                && (path.equals("/api/localsend/v2/info")
                    || path.equals("/api/localsend/v1/info"))) {
            LocalSend.DeviceInfo ours = ourInfo(null);
            ours.port = null;
            ours.protocol = null;
            writeJson(out, 200, LocalSend.encodeDeviceInfo(ours, false));
        } else if (req.method.equals("POST")
                && (path.equals("/api/localsend/v2/register")
                    || path.equals("/api/localsend/v1/register"))) {
            handleRegister(req, peerIp, peerFp, out);
        } else if (req.method.equals("POST")
                && path.equals("/api/localsend/v2/prepare-upload")) {
            handlePrepare(req, peerIp, peerFp, out);
        } else if (req.method.equals("POST")
                && path.equals("/api/localsend/v2/upload")) {
            handleUpload(req, peerIp, out, false);
        } else if (req.method.equals("POST")
                && path.equals("/api/prism/v1/upload-part")) {
            handleUpload(req, peerIp, out, true);
        } else if (req.method.equals("POST")
                && path.equals("/api/localsend/v2/cancel")) {
            handleCancel(req, peerIp, out);
        } else {
            writeStatus(out, 404, "Not found");
        }
    }

    private void writeJson(OutputStream out, int code, String json)
            throws IOException {
        byte[] body = json.getBytes(StandardCharsets.UTF_8);
        String head = "HTTP/1.1 " + code + " " + reason(code) + "\r\n"
                + "Content-Type: application/json\r\n"
                + "Content-Length: " + body.length + "\r\n"
                + "Connection: close\r\n\r\n";
        out.write(head.getBytes(StandardCharsets.UTF_8));
        out.write(body);
    }

    private void writeStatus(OutputStream out, int code, String message)
            throws IOException {
        if (code == 204 || code == 200 && message == null) {
            out.write(("HTTP/1.1 " + code + " " + reason(code) + "\r\n"
                    + "Content-Length: 0\r\nConnection: close\r\n\r\n")
                    .getBytes(StandardCharsets.UTF_8));
            return;
        }
        writeJson(out, code, LocalSend.statusJson(message));
    }

    private static String reason(int code) {
        switch (code) {
            case 200: return "OK";
            case 204: return "No Content";
            case 400: return "Bad Request";
            case 401: return "Unauthorized";
            case 403: return "Forbidden";
            case 404: return "Not Found";
            case 408: return "Request Timeout";
            case 409: return "Conflict";
            case 429: return "Too Many Requests";
            case 500: return "Internal Server Error";
            case 507: return "Insufficient Storage";
            default: return "Status";
        }
    }

    private byte[] readBody(HttpRequest req, int cap) throws IOException {
        if (req.contentLength > cap)
            throw new IOException("body too large");
        return readAll(req.body, cap);
    }

    private void handleRegister(HttpRequest req, String peerIp, String peerFp,
                                OutputStream out) throws IOException {
        LocalSend.DeviceInfo info;
        try {
            info = LocalSend.parseDeviceInfo(new String(
                    readBody(req, 1 << 20), StandardCharsets.UTF_8));
        } catch (Exception e) {
            writeStatus(out, 400, "Invalid body");
            return;
        }
        int devPort = info.port == null ? LocalSend.DEFAULT_PORT : info.port;
        heardOf(deviceFrom(info, peerIp, devPort, info.https(), peerFp, false));
        LocalSend.DeviceInfo ours = ourInfo(null);
        ours.port = null;
        ours.protocol = null;
        writeJson(out, 200, LocalSend.encodeDeviceInfo(ours, false));
    }

    private void handlePrepare(HttpRequest req, String peerIp, String peerFp,
                               OutputStream out) throws IOException {
        LocalSend.PrepareRequest request;
        try {
            request = LocalSend.parsePrepare(new String(
                    readBody(req, 32 << 20), StandardCharsets.UTF_8));
        } catch (Exception e) {
            writeStatus(out, 400, "Invalid body");
            return;
        }
        if (request.files.isEmpty()) {
            writeStatus(out, 400, "Request must contain at least one file");
            return;
        }
        if (request.files.size() > LocalSend.MAX_FILES) {
            writeStatus(out, 400, "Too many files");
            return;
        }
        // PIN, with a short lockout after repeated wrong ones (upstream).
        LocalSend.PinGate.Result pinResult = pinGate.check(pin,
                req.query.get("pin"), peerIp, System.currentTimeMillis());
        if (pinResult == LocalSend.PinGate.Result.TOO_MANY) {
            writeStatus(out, 429, "Too many requests");
            return;
        }
        if (pinResult == LocalSend.PinGate.Result.REQUIRED) {
            writeStatus(out, 401, "PIN required");
            return;
        }
        int devPort = request.info.port == null
                ? LocalSend.DEFAULT_PORT : request.info.port;
        boolean verified = peerFp != null;
        Device dev = upsertDevice(deviceFrom(request.info, peerIp, devPort,
                request.info.https(), peerFp, false));

        String message = request.message();
        if (message != null) {
            TextMessage msg = new TextMessage();
            msg.id = UUID.randomUUID().toString();
            msg.device = dev;
            msg.text = message;
            msg.at = System.currentTimeMillis();
            for (Listener l : listeners) l.onMessage(msg);
            addMessageHistory(dev, message, "in");
            notifyText(dev, message);
            writeStatus(out, 204, null);
            return;
        }

        final Incoming inc = new Incoming();
        inc.id = UUID.randomUUID().toString();
        inc.ip = peerIp;
        inc.peer = dev;
        inc.verified = verified;
        inc.folderUri = settings.sendFolderUri();
        inc.folderLabel = settings.sendFolderName();
        for (Map.Entry<String, LocalSend.FileDto> e : request.files.entrySet()) {
            InFile f = new InFile();
            f.dto = e.getValue();
            String rel = LocalSend.safeRelative(f.dto.fileName);
            f.rel = rel == null
                    ? LocalSend.fallbackName(f.dto.fileName, e.getKey()) : rel;
            inc.files.put(e.getKey(), f);
        }
        long total = request.totalSize();
        long free = Storage.freeSpace();
        boolean enough = free < 0 || free >= total;
        boolean auto = verified && dev.favourite && enough;
        synchronized (this) {
            if (!running) {
                writeStatus(out, 500, "Not running");
                return;
            }
            if (incoming != null) {
                writeStatus(out, 409, "Blocked by another session");
                return;
            }
            incoming = inc;
        }

        Boolean decision;
        if (auto) {
            decision = Boolean.TRUE;
            inc.decision = decision;
        } else {
            IncomingRequest shown = requestOf(inc);
            for (Listener l : listeners) l.onRequest(shown);
            notifyRequest(dev, total);
            boolean answered;
            try {
                answered = inc.decide.await(LocalSend.DECIDE_TIMEOUT_MS,
                        TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                answered = false;
            }
            if (!answered && inc.decision == null) {
                closeRequest(inc, "timeout");
                writeStatus(out, 403, "Rejected");
                return;
            }
            decision = inc.decision;
        }
        if (decision == null || !decision || inc.cancelled.get()) {
            closeRequest(inc, "declined");
            writeStatus(out, 403, "Rejected");
            return;
        }

        // Accepted: tokens for the chosen files, a transfer to show.
        LocalSend.PrepareResponse response = new LocalSend.PrepareResponse();
        response.sessionId = inc.id;
        Transfer t = new Transfer();
        t.id = inc.id;
        t.direction = "in";
        t.device = dev;
        t.startedAt = System.currentTimeMillis();
        t.folder = inc.folderUri == null || inc.folderUri.isEmpty()
                ? "Download/Prism/Prism Send"
                : (inc.folderLabel == null || inc.folderLabel.isEmpty()
                        ? "Custom folder" : inc.folderLabel);
        long acceptedTotal = 0;
        int acceptedCount = 0;
        synchronized (inc) {
            for (Map.Entry<String, InFile> e : inc.files.entrySet()) {
                if (inc.acceptedIds == null
                        || inc.acceptedIds.contains(e.getKey())) {
                    String token = UUID.randomUUID().toString()
                            .replace("-", "");
                    e.getValue().token = token;
                    response.files.put(e.getKey(), token);
                    acceptedTotal += Math.max(0, e.getValue().dto.size);
                    acceptedCount++;
                    t.fileDone.put(e.getKey(), e.getValue().received);
                    if (t.files.size() < 300) {
                        FileProgress fp = new FileProgress();
                        fp.id = e.getKey();
                        fp.name = e.getValue().rel;
                        fp.size = e.getValue().dto.size;
                        t.files.add(fp);
                    }
                }
            }
        }
        if (response.files.isEmpty()) {
            synchronized (this) { if (incoming == inc) incoming = null; }
            writeStatus(out, 204, null);
            return;
        }
        Collections.sort(t.files, new Comparator<FileProgress>() {
            @Override public int compare(FileProgress a, FileProgress b) {
                return a.name.toLowerCase(Locale.ROOT)
                        .compareTo(b.name.toLowerCase(Locale.ROOT));
            }
        });
        inc.accepted = true;
        t.fileCount = acceptedCount;
        t.total = acceptedTotal;
        t.state = LocalSend.State.SENDING;
        t.lastTickMs = System.currentTimeMillis();
        synchronized (transfers) { transfers.put(t.id, t); }
        emitTransfer(t);
        SendForegroundService.start(ctx);
        writeJson(out, 200, LocalSend.encodePrepareResponse(response));
    }

    private IncomingRequest requestOf(Incoming inc) {
        IncomingRequest r = new IncomingRequest();
        r.id = inc.id;
        r.device = inc.peer;
        r.ip = inc.ip;
        r.verified = inc.verified;
        r.folderLabel = inc.folderUri == null || inc.folderUri.isEmpty()
                ? "Download/Prism/Prism Send"
                : (inc.folderLabel == null || inc.folderLabel.isEmpty()
                        ? "Custom folder" : inc.folderLabel);
        List<FileProgress> files = new ArrayList<>();
        long total = 0;
        for (Map.Entry<String, InFile> e : inc.files.entrySet()) {
            FileProgress fp = new FileProgress();
            fp.id = e.getKey();
            fp.name = e.getValue().rel;
            fp.size = e.getValue().dto.size;
            files.add(fp);
            total += Math.max(0, fp.size);
        }
        Collections.sort(files, new Comparator<FileProgress>() {
            @Override public int compare(FileProgress a, FileProgress b) {
                return a.name.toLowerCase(Locale.ROOT)
                        .compareTo(b.name.toLowerCase(Locale.ROOT));
            }
        });
        r.fileCount = files.size();
        r.total = total;
        r.files = files.size() > 500 ? files.subList(0, 500) : files;
        r.freeSpace = Storage.freeSpace();
        r.at = System.currentTimeMillis();
        return r;
    }

    private void closeRequest(Incoming inc, String reason) {
        boolean removed;
        synchronized (this) {
            removed = incoming == inc;
            if (removed) incoming = null;
        }
        if (removed && !"declined".equals(reason))
            for (Listener l : listeners) l.onRequestClosed(inc.id, reason);
        else if (removed)
            for (Listener l : listeners) l.onRequestClosed(inc.id, reason);
    }

    /** The user's answer; remember = accept this device without asking. */
    public void respond(String requestId, boolean accept,
                        List<String> fileIds, boolean remember) {
        Incoming inc = incoming;
        if (inc == null || !inc.id.equals(requestId) || inc.decision != null)
            return;
        if (accept && remember && inc.verified)
            setFavourite(inc.peer.fingerprint, inc.peer.alias, true);
        inc.acceptedIds = fileIds;
        inc.decision = accept;
        inc.decide.countDown();
    }

    private void handleCancel(HttpRequest req, String peerIp, OutputStream out)
            throws IOException {
        String session = req.query.get("sessionId");
        Incoming inc = incoming;
        boolean match = inc != null && inc.ip.equals(peerIp)
                && (session == null || session.equals(inc.id));
        if (match) {
            inc.cancelled.set(true);
            boolean wasDeciding = inc.decision == null;
            if (wasDeciding) {
                inc.decision = Boolean.FALSE;
                inc.decide.countDown();
                for (Listener l : listeners)
                    l.onRequestClosed(inc.id, "cancelled");
            }
            removeUnfinished(inc);
            synchronized (this) { if (incoming == inc) incoming = null; }
            if (inc.accepted) {
                Transfer t;
                synchronized (transfers) { t = transfers.get(inc.id); }
                if (t != null) {
                    t.cancelled.set(true);
                    finish(t, LocalSend.State.CANCELLED, "cancelledByOther");
                }
            }
        }
        writeStatus(out, 200, null);
    }

    private static final class Claim {
        Incoming inc;
        InFile file;
        String fileId;
        Transfer transfer;
        long offset, length;
        boolean part;
    }

    private void handleUpload(HttpRequest req, String peerIp, OutputStream out,
                              boolean part) throws IOException {
        String session = req.query.get("sessionId");
        String fileId = req.query.get("fileId");
        String token = req.query.get("token");
        if (session == null || fileId == null || token == null) {
            writeStatus(out, 400, "Missing parameters");
            return;
        }
        long offset = 0, length = -1;
        if (part) {
            try {
                offset = Long.parseLong(req.query.get("offset"));
                length = Long.parseLong(req.query.get("length"));
            } catch (Exception e) {
                writeStatus(out, 400, "Missing parameters");
                return;
            }
        }
        Claim claim = new Claim();
        claim.fileId = fileId;
        claim.part = part;
        int error = claimUpload(session, fileId, token, peerIp, offset, length,
                part, claim);
        if (error != 0) {
            writeStatus(out, error, error == 507 ? "Insufficient storage"
                    : error == 409 ? "Already receiving"
                    : "Invalid token or IP address");
            return;
        }
        if (part) claim.transfer.fast = true;
        setFileState(claim.transfer, fileId, "moving", null);
        int result = writeUpload(req, claim);
        if (result == 200) {
            boolean complete;
            boolean failedCleanup = false;
            boolean allOver = false;
            String uriToDelete = null;
            synchronized (claim.inc) {
                claim.file.busy = false;
                if (part) {
                    claim.file.rangesBusy.removeIf(new java.util.function.Predicate<long[]>() {
                        @Override public boolean test(long[] r) {
                            return r[0] == claim.offset;
                        }
                    });
                    claim.file.rangesDone.add(
                            new long[]{claim.offset, claim.length});
                } else {
                    claim.file.rangesDone.clear();
                    claim.file.rangesDone.add(
                            new long[]{0, claim.file.dto.size});
                }
                complete = LocalSend.rangesComplete(claim.file.rangesDone,
                        claim.file.dto.size);
                // Last sibling part of an already-failed file: nobody else
                // will remove the partial target or end the session.
                if (!complete && claim.file.failed
                        && claim.file.rangesBusy.isEmpty()) {
                    failedCleanup = true;
                    if (!claim.file.done) uriToDelete = claim.file.targetUri;
                    long got = claim.file.received.getAndSet(0);
                    claim.transfer.doneCounter.addAndGet(-Math.min(got,
                            claim.transfer.doneCounter.get()));
                    allOver = incomingOver(claim.inc);
                }
            }
            if (complete) finishFile(claim, out);
            else if (failedCleanup) {
                if (uriToDelete != null) Storage.delete(ctx, uriToDelete);
                if (allOver && !claim.inc.cancelled.get())
                    endSession(claim.inc, claim.transfer, true);
                else emitTransfer(claim.transfer);
                writeStatus(out, 200, null);
            } else writeStatus(out, 200, null);
        } else {
            failFile(claim, result);
            writeStatus(out, result, "Upload failed");
        }
    }

    /** Validate session/token/IP/range and create the target (upstream claim). */
    private int claimUpload(String session, String fileId, String token,
                            String peerIp, long offset, long length,
                            boolean part, Claim claim) {
        Transfer t;
        synchronized (transfers) { t = transfers.get(session); }
        if (t == null || t.state.isOver()) return 403;
        Incoming inc = incoming;
        if (inc == null || !inc.id.equals(session) || !inc.accepted) return 403;
        if (!inc.ip.equals(peerIp)) return 403;
        InFile f;
        synchronized (inc) {
            f = inc.files.get(fileId);
            if (f == null || f.token == null || !f.token.equals(token))
                return 403;
            if (f.done || f.failed) return 409;
            if (!part) {
                if (f.busy || !f.rangesBusy.isEmpty()) return 409;
                f.busy = true;
                claim.offset = 0;
                claim.length = f.dto.size;
            } else {
                long end = offset + length;
                if (length <= 0 || offset < 0 || end > f.dto.size) return 400;
                if (f.busy
                        || LocalSend.rangesOverlap(f.rangesDone, offset, end)
                        || LocalSend.rangesOverlap(f.rangesBusy, offset, end))
                    return 409;
                f.rangesBusy.add(new long[]{offset, length});
                claim.offset = offset;
                claim.length = length;
            }
        }
        claim.inc = inc;
        claim.file = f;
        claim.transfer = t;
        try {
            ensureReceiveTarget(inc, f);
        } catch (IOException e) {
            synchronized (inc) {
                f.busy = false;
                f.rangesBusy.removeIf(new java.util.function.Predicate<long[]>() {
                    @Override public boolean test(long[] r) {
                        return r[0] == claim.offset;
                    }
                });
            }
            return isDiskFull(e) ? 507 : 500;
        }
        return 0;
    }

    private static boolean isDiskFull(Throwable e) {
        String msg = String.valueOf(e.getMessage()).toLowerCase(Locale.ROOT);
        return msg.contains("no space") || msg.contains("enospc")
                || msg.contains("not enough");
    }

    /**
     * Where a received file goes: Download/Prism/Prism Send/<rel> via
     * MediaStore (pending until complete), or the chosen SAF folder.
     * Names are uniquified, never overwritten (upstream unique_path).
     */
    private void ensureReceiveTarget(Incoming inc, InFile f) throws IOException {
        synchronized (f) {
            if (f.targetUri != null) return;
            int slash = f.rel.lastIndexOf('/');
            String dir = slash > 0 ? f.rel.substring(0, slash) : "";
            String name = slash > 0 ? f.rel.substring(slash + 1) : f.rel;
            if (inc.folderUri != null && !inc.folderUri.isEmpty()) {
                Uri tree = Uri.parse(inc.folderUri);
                Uri dirUri = Storage.safDirPath(ctx, tree, dir, true);
                if (dirUri == null)
                    throw new IOException("Cannot create the folder");
                final Uri dirF = dirUri;
                String unique = LocalSend.uniqueName(name,
                        new java.util.function.Predicate<String>() {
                            @Override public boolean test(String n) {
                                return Storage.safExists(ctx, tree, dirF, n)
                                        || Storage.safExists(ctx, tree, dirF,
                                                n + ".prismpart");
                            }
                        });
                String label = inc.folderLabel == null
                        || inc.folderLabel.isEmpty()
                        ? "Custom folder" : inc.folderLabel;
                Storage.Target target = Storage.createSafIn(ctx, tree, dirUri,
                        unique, label + (dir.isEmpty() ? "" : "/" + dir));
                if (target == null)
                    throw new IOException("Cannot create the file");
                f.targetUri = target.uri.toString();
                f.displayPath = target.displayPath;
                f.rel = dir.isEmpty() ? unique : dir + "/" + unique;
            } else {
                String rel = "Download/Prism/Prism Send"
                        + (dir.isEmpty() ? "" : "/" + dir);
                String unique = LocalSend.uniqueName(name,
                        new java.util.function.Predicate<String>() {
                            @Override public boolean test(String n) {
                                return Storage.mediaStoreExists(ctx, rel, n);
                            }
                        });
                Storage.Target target = Storage.createMediaStorePath(ctx, rel,
                        unique);
                if (target == null)
                    throw new IOException("Cannot create the file");
                f.targetUri = target.uri.toString();
                f.displayPath = target.displayPath;
                f.rel = dir.isEmpty() ? unique : dir + "/" + unique;
            }
        }
    }

    /** Stream the body into the target at the claim offset; 200 or a code. */
    private int writeUpload(HttpRequest req, Claim claim) {
        InFile f = claim.file;
        long length = claim.length;
        Sink sink = null;
        try {
            sink = Storage.openSink(ctx, Uri.parse(f.targetUri));
            if (!claim.part) sink.setLength(0);
            else if (sink.length() < f.dto.size) sink.setLength(f.dto.size);
            byte[] buf = new byte[256 * 1024];
            long written = 0;
            long deadline = System.currentTimeMillis() + 60_000;
            while (written < length) {
                if (claim.inc.cancelled.get()
                        || claim.transfer.cancelled.get()) return 409;
                int want = (int) Math.min(buf.length, length - written);
                int n = req.body.read(buf, 0, want);
                if (n < 0) return 400;
                if (n == 0) {
                    if (System.currentTimeMillis() > deadline) return 408;
                    continue;
                }
                deadline = System.currentTimeMillis() + 60_000;
                sink.writeAt(claim.offset + written, buf, 0, n);
                written += n;
                f.received.addAndGet(n);
                claim.transfer.doneCounter.addAndGet(n);
            }
            sink.sync();
            return 200;
        } catch (IOException e) {
            return isDiskFull(e) ? 507 : 500;
        } finally {
            if (sink != null) try { sink.close(); } catch (Exception ignored) {}
        }
    }

    private void finishFile(Claim claim, OutputStream out) throws IOException {
        Incoming inc = claim.inc;
        InFile f = claim.file;
        String finalUri = f.targetUri;
        String name = f.rel.substring(f.rel.lastIndexOf('/') + 1);
        Uri uri = Uri.parse(f.targetUri);
        if (DocumentsContract.isDocumentUri(ctx, uri)) {
            Uri tree = Uri.parse(inc.folderUri);
            Uri renamed = Storage.finishSaf(ctx, tree, uri, name);
            finalUri = renamed.toString();
        } else {
            Storage.finishMediaStore(ctx, uri);
        }
        boolean allOver, anyFailed;
        synchronized (inc) {
            f.done = true;
            f.busy = false;
            f.targetUri = finalUri;
            allOver = true;
            anyFailed = false;
            for (InFile other : inc.files.values()) {
                if (other.token == null) continue;
                if (!other.done && !other.failed) allOver = false;
                if (other.failed) anyFailed = true;
            }
        }
        setFileState(claim.transfer, claim.fileId, "done", f.displayPath);
        if (settings.sendAddToList()) addReceivedToList(inc, f, finalUri);
        if (allOver) endSession(inc, claim.transfer, anyFailed);
        else emitTransfer(claim.transfer);
        writeStatus(out, 200, null);
    }

    /** Caller must hold synchronized(inc). Sibling parts still writing to a
     *  failed file keep the session open until the last one settles. */
    private boolean incomingOver(Incoming inc) {
        for (InFile other : inc.files.values()) {
            if (!other.rangesBusy.isEmpty()) return false;
            if (other.token != null && !other.done && !other.failed)
                return false;
        }
        return true;
    }

    private void failFile(Claim claim, int code) {
        Incoming inc = claim.inc;
        InFile f = claim.file;
        boolean allOver;
        String uriToDelete = null;
        synchronized (inc) {
            f.failed = true;
            f.busy = false;
            if (claim.part) {
                final long failedOffset = claim.offset;
                f.rangesBusy.removeIf(new java.util.function.Predicate<long[]>() {
                    @Override public boolean test(long[] r) {
                        return r[0] == failedOffset;
                    }
                });
            }
            // Only delete/reset when no sibling part is still writing to the
            // target; the last sibling to settle does it (see handleUpload).
            if (f.rangesBusy.isEmpty()) {
                if (!f.done) uriToDelete = f.targetUri;
                long got = f.received.getAndSet(0);
                claim.transfer.doneCounter.addAndGet(
                        -Math.min(got, claim.transfer.doneCounter.get()));
            }
            allOver = incomingOver(inc);
        }
        // Unfinished pieces are removed (upstream fail_file).
        if (uriToDelete != null) Storage.delete(ctx, uriToDelete);
        setFileState(claim.transfer, claim.fileId, "failed", null);
        if (code == 507) claim.transfer.error = "diskFull";
        if (allOver && !inc.cancelled.get())
            endSession(inc, claim.transfer, true);
        else emitTransfer(claim.transfer);
    }

    private void endSession(Incoming inc, Transfer t, boolean failures) {
        boolean someDone = false;
        synchronized (inc) {
            for (InFile f : inc.files.values())
                if (f.token != null && f.done) someDone = true;
        }
        synchronized (this) { if (incoming == inc) incoming = null; }
        LocalSend.State state = !failures ? LocalSend.State.DONE
                : someDone ? LocalSend.State.PARTIAL : LocalSend.State.FAILED;
        String error = failures
                ? (t.error != null ? t.error : "someFailed") : null;
        finish(t, state, error);
        if (state == LocalSend.State.DONE || state == LocalSend.State.PARTIAL)
            notifyReceived(inc.peer, t);
    }

    private void removeUnfinished(Incoming inc) {
        synchronized (inc) {
            for (InFile f : inc.files.values())
                if (!f.done && f.targetUri != null)
                    Storage.delete(ctx, f.targetUri);
        }
    }

    /** Received files also show in the download list (upstream addToList). */
    private void addReceivedToList(Incoming inc, InFile f, String finalUri) {
        try {
            Models.DownloadItem item = new Models.DownloadItem();
            item.url = "prism-send://" + inc.peer.alias;
            item.fileName = f.rel.substring(f.rel.lastIndexOf('/') + 1);
            item.description = "Prism Send · " + inc.peer.alias;
            item.status = "completed";
            item.totalSize = f.dto.size;
            item.downloaded = f.dto.size;
            item.categoryId = Models.classify(
                    Db.get(ctx).categories(), item.fileName);
            List<Models.DownloadQueue> queues = Db.get(ctx).queues();
            item.queueId = queues.isEmpty() ? 0 : queues.get(0).id;
            item.targetUri = finalUri;
            item.savePath = f.displayPath == null ? "" : f.displayPath;
            item.kind = "send";
            item.addedAt = System.currentTimeMillis();
            item.finishedAt = item.addedAt;
            Manager.get(ctx).addReceived(item);
        } catch (Exception ignored) {}
    }

    // ------------------------------------------------------ transfer state
    private void setState(Transfer t, LocalSend.State next) {
        if (t.state == next) { emitTransfer(t); return; }
        if (t.state.canGoTo(next)) t.state = next;
        emitTransfer(t);
    }

    private void setFileState(Transfer t, String fileId, String state,
                              String path) {
        synchronized (t.files) {
            for (FileProgress fp : t.files)
                if (fp.id.equals(fileId)) {
                    fp.state = state;
                    if (path != null) fp.path = path;
                }
        }
    }

    private void finish(Transfer t, LocalSend.State state, String error) {
        HistoryEntry entry = null;
        synchronized (t) {
            if (t.state.isOver()) return;
            t.state = state;
            t.error = error;
            t.finishedAt = System.currentTimeMillis();
            t.speed = 0;
            boolean ok = state == LocalSend.State.DONE;
            boolean worth = state != LocalSend.State.BUSY
                    && state != LocalSend.State.DECLINED
                    && (ok || t.doneCounter.get() > 0 || t.text != null
                        || state == LocalSend.State.PARTIAL);
            if (worth) {
                entry = new HistoryEntry();
                entry.id = t.id;
                entry.direction = t.direction;
                entry.device = t.device.alias;
                entry.at = t.startedAt;
                entry.fileCount = t.fileCount;
                entry.total = t.total;
                entry.text = t.text;
                entry.folder = t.folder;
                entry.ok = ok;
                synchronized (t.files) {
                    for (FileProgress fp : t.files) {
                        if (entry.names.size() < 5) entry.names.add(fp.name);
                        if (fp.path != null && entry.paths.size() < 50)
                            entry.paths.add(fp.path);
                    }
                }
                loadHistory();
                synchronized (history) {
                    history.add(0, entry);
                    while (history.size() > 100)
                        history.remove(history.size() - 1);
                }
            }
        }
        emitTransfer(t);
        if (entry != null) {
            saveHistory();
            for (Listener l : listeners) l.onHistory();
        }
    }

    private void addMessageHistory(Device peer, String text, String direction) {
        HistoryEntry entry = new HistoryEntry();
        entry.id = UUID.randomUUID().toString();
        entry.direction = direction;
        entry.device = peer.alias;
        entry.at = System.currentTimeMillis();
        entry.total = text.getBytes(StandardCharsets.UTF_8).length;
        entry.text = text.length() > 20_000
                ? text.substring(0, 20_000) : text;
        entry.ok = true;
        loadHistory();
        synchronized (history) {
            history.add(0, entry);
            while (history.size() > 100) history.remove(history.size() - 1);
        }
        saveHistory();
        for (Listener l : listeners) l.onHistory();
    }

    /** Record a sent text in history (prepare answered 204 counts done). */
    public void noteSentText(Device peer, String text) {
        addMessageHistory(peer, text, "out");
    }

    // ------------------------------------------------------------- history
    private synchronized void loadHistory() {
        if (historyLoaded) return;
        historyLoaded = true;
        try {
            Object v = Json.parse(Db.get(ctx).setting("send.history", "[]"));
            if (!(v instanceof List)) return;
            synchronized (history) {
                for (Object o : (List<?>) v) {
                    Map<String, Object> m = Json.obj(o);
                    if (m == null) continue;
                    HistoryEntry e = new HistoryEntry();
                    e.id = Json.str(m, "id", "");
                    e.direction = Json.str(m, "direction", "in");
                    e.device = Json.str(m, "device", "");
                    e.at = Json.num(m, "at", 0);
                    e.total = Json.num(m, "total", 0);
                    e.fileCount = (int) Json.num(m, "fileCount", 0);
                    e.text = Json.str(m, "text", null);
                    e.folder = Json.str(m, "folder", null);
                    e.ok = Json.bool(m, "ok", false);
                    for (Object n : Json.list(m, "names"))
                        if (n instanceof String) e.names.add((String) n);
                    for (Object n : Json.list(m, "paths"))
                        if (n instanceof String) e.paths.add((String) n);
                    history.add(e);
                }
            }
        } catch (Exception ignored) {}
    }

    private void saveHistory() {
        List<Object> out = new ArrayList<>();
        synchronized (history) {
            for (HistoryEntry e : history) {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("id", e.id);
                m.put("direction", e.direction);
                m.put("device", e.device);
                m.put("at", e.at);
                m.put("names", new ArrayList<>(e.names));
                m.put("fileCount", e.fileCount);
                m.put("total", e.total);
                m.put("text", e.text);
                m.put("folder", e.folder);
                m.put("paths", new ArrayList<>(e.paths));
                m.put("ok", e.ok);
                out.add(m);
            }
        }
        Db.get(ctx).putSetting("send.history", Json.write(out));
    }

    public void clearHistory() {
        loadHistory();
        synchronized (history) { history.clear(); }
        saveHistory();
        for (Listener l : listeners) l.onHistory();
    }

    // ---------------------------------------------------------------- tick
    /** Speeds + progress events 4x/second while sending (upstream tick). */
    private void tickLoop() {
        while (running) {
            sleep(250);
            long now = System.currentTimeMillis();
            for (Transfer t : transfers()) {
                if (t.state != LocalSend.State.SENDING) continue;
                long done = t.doneCounter.get();
                double dt = (now - t.lastTickMs) / 1000.0;
                if (dt >= 0.2) {
                    double rate = Math.max(0, done - t.lastDone) / dt;
                    t.ema = t.ema == 0 ? rate : t.ema * 0.7 + rate * 0.3;
                    t.lastDone = done;
                    t.lastTickMs = now;
                    emitTransfer(t);
                }
            }
        }
    }

    private void emitTransfer(Transfer t) {
        long done = t.doneCounter.get();
        t.done = t.total > 0 ? Math.min(done, t.total) : done;
        t.speed = t.state == LocalSend.State.SENDING ? (long) t.ema : 0;
        synchronized (t.files) {
            for (FileProgress fp : t.files) {
                AtomicLong perFile = t.fileDone.get(fp.id);
                if (perFile != null)
                    fp.done = Math.min(perFile.get(), fp.size);
            }
        }
        for (Listener l : listeners) l.onTransfer(t);
    }

    private void emitStatus() {
        for (Listener l : listeners) l.onStatus();
    }

    private void emitDevices() {
        for (Listener l : listeners) l.onDevices();
    }

    // --------------------------------------------------------- notifications
    private static final String CHANNEL = "prism-send";

    private NotificationManager notifications() {
        NotificationManager nm = ctx.getSystemService(NotificationManager.class);
        if (nm != null && Build.VERSION.SDK_INT >= 26
                && nm.getNotificationChannel(CHANNEL) == null) {
            NotificationChannel ch = new NotificationChannel(CHANNEL,
                    "Prism Send", NotificationManager.IMPORTANCE_DEFAULT);
            nm.createNotificationChannel(ch);
        }
        return nm;
    }

    private Notification.Builder notifBuilder() {
        Notification.Builder b = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(ctx, CHANNEL)
                : new Notification.Builder(ctx);
        Intent open = new Intent(ctx, SendActivity.class);
        open.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        PendingIntent pi = PendingIntent.getActivity(ctx, 77, open,
                PendingIntent.FLAG_UPDATE_CURRENT
                        | PendingIntent.FLAG_IMMUTABLE);
        return b.setSmallIcon(android.R.drawable.stat_sys_download_done)
                .setContentIntent(pi).setAutoCancel(true);
    }

    private void notifyRequest(Device dev, long total) {
        if (uiOpen || !settings.notifications()) return;
        I18n i18n = I18n.get(ctx);
        Notification n = notifBuilder()
                .setContentTitle(i18n.t("{device} wants to send you files",
                        "device", dev.alias))
                .setContentText(com.sepehr.prism.util.Format.bytes(total))
                .build();
        NotificationManager nm = notifications();
        if (nm != null) nm.notify(7101, n);
    }

    private void notifyText(Device dev, String text) {
        if (!settings.notifications()) return;
        I18n i18n = I18n.get(ctx);
        Notification n = notifBuilder()
                .setContentTitle(i18n.t("Text from {device}",
                        "device", dev.alias))
                .setContentText(text.length() > 120
                        ? text.substring(0, 120) : text)
                .setStyle(new Notification.BigTextStyle().bigText(text))
                .build();
        NotificationManager nm = notifications();
        if (nm != null) nm.notify(7102, n);
    }

    private void notifyReceived(Device dev, Transfer t) {
        if (!settings.notifications()) return;
        I18n i18n = I18n.get(ctx);
        Notification n = notifBuilder()
                .setContentTitle(i18n.t("Received files"))
                .setContentText(dev.alias + " · "
                        + com.sepehr.prism.util.Format.bytes(t.total))
                .build();
        NotificationManager nm = notifications();
        if (nm != null) nm.notify(7103, n);
    }

    // -------------------------------------------------------------- helpers
    static byte[] readAll(InputStream in, int cap) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[64 * 1024];
        int n;
        while ((n = in.read(buf)) >= 0) {
            if (n == 0) continue;
            if (out.size() + n > cap) throw new IOException("too large");
            out.write(buf, 0, n);
        }
        return out.toByteArray();
    }

    private static void sleep(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException ignored) {}
    }

    private static void closeQuiet(Closeable c) {
        try { if (c != null) c.close(); } catch (Exception ignored) {}
    }
    private static void closeQuiet(ServerSocket s) {
        try { if (s != null) s.close(); } catch (Exception ignored) {}
    }
    private static void closeQuiet(Socket s) {
        try { if (s != null) s.close(); } catch (Exception ignored) {}
    }
}
