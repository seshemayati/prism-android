package com.sepehr.prism.proto;

import com.sepehr.prism.core.ProxySpec;
import com.sepehr.prism.engine.RateLimiter;
import com.sepehr.prism.engine.Segment;
import com.sepehr.prism.engine.Sink;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

/**
 * FTP / FTPS downloads, mirroring upstream prism-engine ftp.rs: passive mode
 * (EPSV, falling back to PASV), SIZE/MDTM probe and resume validation,
 * multiple connections via REST + RETR per segment, resume from persisted
 * segment state. Explicit FTPS (AUTH TLS + PBSZ 0 + PROT P) on the standard
 * port; implicit FTPS when the port is 990 (or state says so).
 *
 * Proxy: a SOCKS5 proxy carries both control and data connections. An
 * HTTP(S) proxy cannot carry FTP and is reported, not silently ignored.
 * The channel is abstracted so protocol framing is unit-testable with an
 * in-process fake server (this VM blocks Java sockets).
 */
public final class Ftp {
    private Ftp() {}

    // ------------------------------------------------------------ URL
    public static final class FtpUrl {
        public boolean tls;
        public boolean implicitTls;
        public String host;
        public int port;
        public String username = "", password = "";
        public String path = "/";
        public String fileName() {
            String p = path;
            int slash = p.lastIndexOf('/');
            String name = slash >= 0 ? p.substring(slash + 1) : p;
            try { name = URLDecoder.decode(name, "UTF-8"); }
            catch (Exception ignored) {}
            return name.isEmpty() ? "download" : name;
        }
    }

    public static FtpUrl parseUrl(String url) throws IOException {
        URI uri;
        try { uri = new URI(url.trim()); }
        catch (Exception e) { throw new IOException("bad FTP address: " + url); }
        String scheme = uri.getScheme() == null ? ""
                : uri.getScheme().toLowerCase(Locale.ROOT);
        if (!scheme.equals("ftp") && !scheme.equals("ftps"))
            throw new IOException("not an FTP address: " + url);
        FtpUrl u = new FtpUrl();
        u.tls = scheme.equals("ftps");
        u.host = uri.getHost();
        if (u.host == null) throw new IOException("FTP address has no host");
        u.port = uri.getPort() > 0 ? uri.getPort() : (u.tls ? 21 : 21);
        u.implicitTls = u.tls && u.port == 990;
        String userInfo = uri.getRawUserInfo();
        if (userInfo != null && !userInfo.isEmpty()) {
            int colon = userInfo.indexOf(':');
            try {
                if (colon >= 0) {
                    u.username = URLDecoder.decode(userInfo.substring(0, colon), "UTF-8");
                    u.password = URLDecoder.decode(userInfo.substring(colon + 1), "UTF-8");
                } else {
                    u.username = URLDecoder.decode(userInfo, "UTF-8");
                }
            } catch (Exception ignored) {}
        }
        u.path = uri.getRawPath() == null || uri.getRawPath().isEmpty()
                ? "/" : uri.getRawPath();
        return u;
    }

    // ------------------------------------------------------------ channel
    public interface Channel {
        InputStream in() throws IOException;
        OutputStream out() throws IOException;
        /** Wrap the existing connection in TLS (AUTH TLS / implicit). */
        void startTls(String host, int port) throws IOException;
        void close();
    }

    public interface ChannelFactory {
        Channel connect(String host, int port) throws IOException;
    }

    /** Real sockets, optionally through a SOCKS5 proxy. */
    public static final class SocketChannelFactory implements ChannelFactory {
        public ProxySpec proxy;
        @Override public Channel connect(String host, int port) throws IOException {
            Socket socket;
            if (proxy != null && proxy.isExplicit()
                    && "socks5".equals(proxy.mode)) {
                socket = new Socket(new Proxy(Proxy.Type.SOCKS,
                        new InetSocketAddress(proxy.host, proxy.port)));
            } else if (proxy != null && proxy.isExplicit()) {
                throw new IOException("an HTTP proxy cannot carry FTP; "
                        + "use a SOCKS5 proxy for FTP downloads");
            } else {
                socket = new Socket();
            }
            try {
                socket.connect(new InetSocketAddress(host, port), 15_000);
                socket.setSoTimeout(30_000);
            } catch (IOException | RuntimeException e) {
                try { socket.close(); } catch (Exception ignored) {}
                throw e;
            }
            return new SocketChannel(socket);
        }
    }

    static final class SocketChannel implements Channel {
        private Socket socket;
        SocketChannel(Socket socket) { this.socket = socket; }
        @Override public InputStream in() throws IOException {
            return socket.getInputStream();
        }
        @Override public OutputStream out() throws IOException {
            return socket.getOutputStream();
        }
        @Override public void startTls(String host, int port) throws IOException {
            SSLSocketFactory factory =
                    (SSLSocketFactory) SSLSocketFactory.getDefault();
            SSLSocket tls = (SSLSocket) factory.createSocket(socket, host, port, true);
            tls.setUseClientMode(true);
            tls.startHandshake();
            socket = tls;
        }
        @Override public void close() {
            try { socket.close(); } catch (Exception ignored) {}
        }
    }

    // ------------------------------------------------------------ client
    public static final class Reply {
        public int code;
        public String text = "";
        public boolean ok() { return code >= 200 && code < 400; }
    }

    public static final class Client {
        private final ChannelFactory factory;
        private Channel control;
        private BufferedReader reader;
        private BufferedWriter writer;
        public FtpUrl url;
        public boolean tlsActive;

        public Client(ChannelFactory factory) { this.factory = factory; }

        public void connect(FtpUrl u, String username, String password)
                throws IOException {
            this.url = u;
            control = factory.connect(u.host, u.port);
            try {
                if (u.implicitTls) {
                    control.startTls(u.host, u.port);
                    tlsActive = true;
                }
                openStreams();
                Reply greeting = readReply();
                if (greeting.code != 220)
                    throw new IOException("FTP server refused: " + greeting.text);
                if (u.tls && !u.implicitTls) {
                    Reply auth = command("AUTH TLS");
                    if (!auth.ok())
                        throw new IOException("server does not support AUTH TLS: "
                                + auth.text);
                    control.startTls(u.host, u.port);
                    tlsActive = true;
                    openStreams();
                    command("PBSZ 0");
                    Reply prot = command("PROT P");
                    if (!prot.ok())
                        throw new IOException("PROT P refused: " + prot.text);
                }
                String user = username != null && !username.isEmpty() ? username
                        : (!u.username.isEmpty() ? u.username : "anonymous");
                String pass = password != null && !password.isEmpty() ? password
                        : (!u.password.isEmpty() ? u.password : "prism@localhost");
                Reply r = command("USER " + user);
                if (r.code == 331) r = command("PASS " + pass);
                if (!r.ok())
                    throw new IOException("FTP login failed: " + r.text);
                command("TYPE I");
            } catch (IOException | RuntimeException e) {
                close();
                control = null;
                throw e;
            }
        }

        private void openStreams() throws IOException {
            reader = new BufferedReader(new InputStreamReader(
                    control.in(), StandardCharsets.UTF_8));
            writer = new BufferedWriter(new OutputStreamWriter(
                    control.out(), StandardCharsets.UTF_8));
        }

        /** Read a (possibly multi-line) FTP reply: "220-…" until "220 …". */
        public Reply readReply() throws IOException {
            Reply reply = new Reply();
            StringBuilder text = new StringBuilder();
            while (true) {
                String line = reader.readLine();
                if (line == null) throw new IOException("FTP server closed the connection");
                if (text.length() > 0) text.append('\n');
                text.append(line);
                if (line.length() >= 3
                        && Character.isDigit(line.charAt(0))
                        && Character.isDigit(line.charAt(1))
                        && Character.isDigit(line.charAt(2))) {
                    int code = Integer.parseInt(line.substring(0, 3));
                    if (reply.code == 0) reply.code = code;
                    if (line.length() == 3 || line.charAt(3) == ' ') {
                        if (code == reply.code) break;
                    }
                } else if (reply.code == 0) {
                    // Continuation without a code yet; keep reading.
                    continue;
                }
            }
            reply.text = text.toString();
            return reply;
        }

        public Reply command(String cmd) throws IOException {
            // Strip CR/LF so credentials/paths cannot inject extra commands.
            writer.write(cmd.replace("\r", "").replace("\n", ""));
            writer.write("\r\n");
            writer.flush();
            return readReply();
        }

        /** SIZE probe; -1 when the server does not support it. */
        public long size(String path) throws IOException {
            Reply r = command("SIZE " + path);
            if (r.code != 213) return -1;
            String[] parts = r.text.trim().split("\\s+");
            try { return Long.parseLong(parts[parts.length - 1]); }
            catch (Exception e) { return -1; }
        }

        /** MDTM validator string ("YYYYMMDDHHMMSS"), or null. */
        public String mdtm(String path) throws IOException {
            Reply r = command("MDTM " + path);
            if (r.code != 213) return null;
            String[] parts = r.text.trim().split("\\s+");
            return parts[parts.length - 1];
        }

        /** REST support probe (REST 0 must answer 350). */
        public boolean restSupported() throws IOException {
            return command("REST 0").code == 350;
        }

        /** Open a passive data connection (EPSV first, PASV fallback). */
        public Channel openData() throws IOException {
            Reply epsv = command("EPSV");
            if (epsv.code == 229) {
                int port = parseEpsvPort(epsv.text);
                if (port > 0) return dataChannel(url.host, port);
            }
            Reply pasv = command("PASV");
            if (pasv.code != 227)
                throw new IOException("passive mode refused: " + pasv.text);
            String[] hostPort = parsePasv(pasv.text);
            String host = hostPort[0];
            // Servers behind NAT advertise private addresses; if the
            // advertised host is private and the control host is not, the
            // control host is the reachable one (upstream ftp.rs note).
            if (isPrivateHost(host) && !isPrivateHost(url.host)) host = url.host;
            return dataChannel(host, Integer.parseInt(hostPort[1]));
        }

        private Channel dataChannel(String host, int port) throws IOException {
            Channel data = factory.connect(host, port);
            try {
                if (tlsActive) data.startTls(url.host, port);
            } catch (IOException | RuntimeException e) {
                data.close();
                throw e;
            }
            return data;
        }

        /**
         * RETR a byte range. Sends REST when offset &gt; 0 (or always when
         * {@code alwaysRest}), opens the data connection first like real
         * servers expect, then streams exactly {@code length} bytes
         * (length &lt; 0 = to EOF) to the sink at {@code sinkOffset}.
         */
        public long retr(String path, long offset, long length, Sink sink,
                         long sinkOffset, Throttle throttle,
                         java.util.function.BooleanSupplier stop)
                throws IOException {
            Channel data = openData();
            try {
                if (offset > 0) {
                    Reply rest = command("REST " + offset);
                    if (rest.code != 350)
                        throw new IOException("REST refused: " + rest.text);
                }
                Reply retr = command("RETR " + path);
                if (retr.code != 150 && retr.code != 125)
                    throw new IOException("RETR refused: " + retr.text);
                InputStream in = new BufferedInputStream(data.in());
                byte[] buf = new byte[64 * 1024];
                long written = 0;
                while (length < 0 || written < length) {
                    if (stop != null && stop.getAsBoolean())
                        throw new InterruptedIOException("paused");
                    int want = length < 0 ? buf.length
                            : (int) Math.min(buf.length, length - written);
                    int n = in.read(buf, 0, want);
                    if (n < 0) break;
                    if (n == 0) continue;
                    if (throttle != null && !throttle.acquire(n))
                        throw new InterruptedIOException("paused");
                    sink.writeAt(sinkOffset + written, buf, 0, n);
                    written += n;
                    if (throttle != null) throttle.progress(written);
                }
                data.close();
                Reply done = readReply();
                if (!done.ok() && length >= 0 && written < length)
                    throw new IOException("transfer failed: " + done.text);
                return written;
            } finally {
                data.close();
            }
        }

        public void quit() {
            try { command("QUIT"); } catch (Exception ignored) {}
            if (control != null) control.close();
        }
        public void close() { if (control != null) control.close(); }
    }

    public interface Throttle {
        boolean acquire(int bytes);
        void progress(long writtenInSegment);
    }

    public static int parseEpsvPort(String reply) {
        int open = reply.indexOf('(');
        int close = reply.indexOf(')', open);
        if (open < 0 || close < 0) return -1;
        String inside = reply.substring(open + 1, close);
        // (|||port|) — delimiter is the first character.
        if (inside.length() < 4) return -1;
        char delim = inside.charAt(0);
        String[] parts = inside.split(java.util.regex.Pattern.quote(
                String.valueOf(delim)), -1);
        for (String p : parts) {
            try {
                int port = Integer.parseInt(p.trim());
                if (port > 0) return port;
            } catch (Exception ignored) {}
        }
        return -1;
    }

    /** Returns {host, port} from a 227 reply. */
    public static String[] parsePasv(String reply) throws IOException {
        int open = reply.indexOf('(');
        int close = reply.indexOf(')', open);
        if (open < 0 || close < 0)
            throw new IOException("bad PASV reply: " + reply);
        String[] parts = reply.substring(open + 1, close).split(",");
        if (parts.length != 6) throw new IOException("bad PASV reply: " + reply);
        String host = parts[0].trim() + "." + parts[1].trim() + "."
                + parts[2].trim() + "." + parts[3].trim();
        int port = Integer.parseInt(parts[4].trim()) * 256
                + Integer.parseInt(parts[5].trim());
        return new String[]{host, String.valueOf(port)};
    }

    static boolean isPrivateHost(String host) {
        if (host == null) return false;
        if (host.equals("localhost") || host.startsWith("127.")
                || host.startsWith("10.") || host.startsWith("192.168.")
                || host.startsWith("169.254.")) return true;
        if (host.startsWith("172.")) {
            try {
                int second = Integer.parseInt(host.split("\\.")[1]);
                return second >= 16 && second <= 31;
            } catch (Exception e) { return false; }
        }
        return false;
    }

    public static final class Probe {
        public String fileName;
        public long size = -1;
        public String mdtm;
        public boolean resumable, tls;
    }

    public static Probe probe(ChannelFactory factory, String url,
                              String username, String password) throws IOException {
        FtpUrl u = parseUrl(url);
        Client client = new Client(factory);
        try {
            client.connect(u, username, password);
            Probe p = new Probe();
            p.fileName = u.fileName();
            p.size = client.size(u.path);
            p.mdtm = client.mdtm(u.path);
            p.resumable = client.restSupported();
            p.tls = client.tlsActive;
            return p;
        } finally {
            client.quit();
        }
    }

    // ------------------------------------------------------------ runner
    public static final class Runner extends Proto.BaseRunner {
        public final String url;
        public final ChannelFactory factory;
        public final Sink sink;
        public final int connections;
        public final String username, password;
        private List<Segment> segments = new ArrayList<>();
        private long probedSize = -1;
        private String probedMdtm = "";

        public Runner(String url, ChannelFactory factory, Sink sink,
                      int connections, long speedLimit, List<RateLimiter> extra,
                      String username, String password, String resumeState,
                      Proto.Events events) {
            super(events, speedLimit, extra);
            this.url = url;
            this.factory = factory;
            this.sink = sink;
            this.connections = Math.max(1, connections);
            this.username = username;
            this.password = password;
            Map<String, String> resume = Proto.decodeState(resumeState);
            probedSize = Proto.stateLong(resume, "size", -1);
            probedMdtm = resume.getOrDefault("mdtm", "");
            String segs = resume.getOrDefault("segments", "");
            if (!segs.isEmpty())
                segments = com.sepehr.prism.engine.DownloadEngine
                        .ResumeState.parseSegments(segs);
        }

        @Override public String state() {
            Map<String, String> s = new LinkedHashMap<>();
            s.put("kind", "ftp");
            s.put("size", String.valueOf(probedSize));
            s.put("mdtm", probedMdtm);
            StringBuilder b = new StringBuilder();
            synchronized (segments) {
                for (Segment seg : segments) {
                    if (b.length() > 0) b.append(';');
                    b.append(seg.serialize());
                }
            }
            s.put("segments", b.toString());
            return Proto.encodeState(s);
        }

        @Override protected void closeSinks() throws Exception {
            sink.close();
        }

        public List<Segment> segmentsSnapshot() {
            List<Segment> out = new ArrayList<>();
            synchronized (segments) {
                for (Segment s : segments)
                    out.add(new Segment(s.start, s.pos, s.end));
            }
            return out;
        }

        @Override protected void run() throws Exception {
            FtpUrl u = parseUrl(url);
            Client probe = new Client(factory);
            long size;
            String mdtm;
            boolean rest;
            try {
                probe.connect(u, username, password);
                size = probe.size(u.path);
                mdtm = probe.mdtm(u.path);
                rest = probe.restSupported();
            } finally {
                probe.quit();
            }
            if (size < 0 && mdtm == null)
                throw new IOException("file not found on FTP server: " + u.path);
            // Resume validation: size or MDTM changed -> start over.
            boolean resumeValid = !segments.isEmpty() && size > 0
                    && size == probedSize
                    && (probedMdtm.isEmpty() || mdtm == null
                        || probedMdtm.equals(mdtm));
            if (!resumeValid) segments = new ArrayList<>();
            probedSize = size;
            probedMdtm = mdtm == null ? "" : mdtm;
            totalBytes = size;
            events.onProbed(size, rest && size > 0);
            checkpoint();

            if (size <= 0 || !rest) {
                // Single connection, stream to EOF (REST resume when the
                // server allows it and we have a checkpoint).
                long have = segments.isEmpty() ? 0 : segments.get(0).pos;
                if (!rest) have = 0;
                if (segments.isEmpty())
                    segments.add(new Segment(0, have, Long.MAX_VALUE / 4));
                else segments.get(0).pos = have;
                if (sink.length() > have) sink.setLength(have);
                downloadedBytes.set(have);
                activeConns = 1;
                Client client = new Client(factory);
                try {
                    client.connect(u, username, password);
                    final Segment seg = segments.get(0);
                    final long base = have;
                    final long[] lastCk = {System.currentTimeMillis()};
                    final long[] lastPr = {0};
                    long written = client.retr(u.path, have, -1, sink, have,
                            new Throttle() {
                                @Override public boolean acquire(int bytes) {
                                    return throttle(bytes);
                                }
                                @Override public void progress(long w) {
                                    seg.pos = base + w;
                                    downloadedBytes.set(base + w);
                                    long now = System.currentTimeMillis();
                                    if (now - lastCk[0] >= 2000) {
                                        lastCk[0] = now;
                                        checkpoint();
                                    }
                                    if (now - lastPr[0] >= 250) {
                                        lastPr[0] = now;
                                        Runner.this.progress();
                                    }
                                }
                            },
                            () -> stopRequested());
                    seg.pos = base + written;
                    seg.end = seg.pos;
                    totalBytes = seg.pos;
                } finally {
                    client.close();
                }
                finish();
                return;
            }

            if (segments.isEmpty()) {
                int parts = (int) Math.min(connections,
                        Math.max(1, size / (512 * 1024)));
                long partSize = (size + parts - 1) / parts;
                for (int i = 0; i < parts; i++) {
                    long start = i * partSize;
                    long end = Math.min(size, start + partSize);
                    if (start < end) segments.add(new Segment(start, start, end));
                }
            }
            long have = 0;
            for (Segment s : segments) have += s.downloaded();
            downloadedBytes.set(have);
            progress();

            ExecutorService pool = Executors.newFixedThreadPool(
                    Math.min(connections, segments.size()));
            List<Future<?>> futures = new ArrayList<>();
            for (final Segment seg : segments) {
                if (seg.done()) continue;
                futures.add(pool.submit(() -> {
                    downloadSegment(u, seg);
                    return null;
                }));
            }
            activeConns = futures.size();
            try {
                for (Future<?> f : futures) {
                    try { f.get(); }
                    catch (ExecutionException e) {
                        Throwable cause = e.getCause();
                        if (cause instanceof Exception) throw (Exception) cause;
                        throw e;
                    }
                }
            } finally {
                pool.shutdownNow();
            }
            if (stopRequested()) throw new InterruptedException("paused");
            long done = 0;
            for (Segment s : segments) done += s.downloaded();
            if (done < size)
                throw new IOException("FTP transfer incomplete: " + done
                        + " of " + size + " bytes");
            finish();
        }

        private final java.util.concurrent.atomic.AtomicLong lastCheckpointAt =
                new java.util.concurrent.atomic.AtomicLong(
                        System.currentTimeMillis());
        private final java.util.concurrent.atomic.AtomicLong lastProgressAt =
                new java.util.concurrent.atomic.AtomicLong(0);

        private void downloadSegment(FtpUrl u, final Segment seg) throws Exception {
            Client client = new Client(factory);
            try {
                client.connect(u, username, password);
                long offset = seg.pos;
                long length = seg.end - seg.pos;
                if (length <= 0) return;
                final long base = offset;
                long written = client.retr(u.path, offset, length, sink, offset,
                        new Throttle() {
                            @Override public boolean acquire(int bytes) {
                                return throttle(bytes);
                            }
                            @Override public void progress(long w) {
                                seg.pos = base + w;
                                long total = 0;
                                synchronized (segments) {
                                    for (Segment s : segments)
                                        total += s.downloaded();
                                }
                                downloadedBytes.set(total);
                                long now = System.currentTimeMillis();
                                long lc = lastCheckpointAt.get();
                                if (now - lc >= 2000
                                        && lastCheckpointAt.compareAndSet(lc, now))
                                    checkpoint();
                                long lp = lastProgressAt.get();
                                if (now - lp >= 250
                                        && lastProgressAt.compareAndSet(lp, now))
                                    Runner.this.progress();
                            }
                        },
                        () -> stopRequested());
                seg.pos = base + written;
                if (written < length && !stopRequested())
                    throw new IOException("FTP segment ended early: " + written
                            + " of " + length);
            } finally {
                client.close();
            }
        }

        private void finish() throws IOException {
            sink.sync();
            downloadedBytes.set(totalBytes > 0 ? totalBytes : downloadedBytes.get());
            progress();
            checkpoint();
            reportCompleted(downloadedBytes.get());
        }
    }
}
