package com.sepehr.prism.core;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.*;

/**
 * HTTP authentication beyond Basic: Digest challenge-response (RFC 7616,
 * MD5 / MD5-sess / SHA-256, qop=auth) and NTLMv2 (type 1/2/3 handshake,
 * MS-NLMP) — pure logic, JVM-tested against RFC vectors.
 *
 * Transport note: Digest is stateless per request, so it works over
 * HttpURLConnection with a retry. NTLM is connection-bound in principle;
 * HttpURLConnection pools connections but does not guarantee the type-3
 * message rides the same socket as the type-1. In practice servers that
 * keep the connection alive in the pool accept it; strict servers may
 * reject. Documented in docs/FIDELITY.md.
 */
public final class Auth {
    private static final SecureRandom RNG = new SecureRandom();
    private Auth() {}

    // ---------------------------------------------------------------- Basic
    public static String basic(String user, String pass) {
        String cred = user + ":" + (pass == null ? "" : pass);
        return "Basic " + Base64.getEncoder().encodeToString(cred.getBytes(StandardCharsets.UTF_8));
    }

    // --------------------------------------------------------------- Digest
    /** Parses a WWW-Authenticate challenge value (without the scheme). */
    public static Map<String, String> parseChallenge(String value) {
        Map<String, String> out = new LinkedHashMap<>();
        if (value == null) return out;
        int i = 0, n = value.length();
        while (i < n) {
            while (i < n && (value.charAt(i) == ' ' || value.charAt(i) == ',')) i++;
            int eq = value.indexOf('=', i);
            if (eq < 0) break;
            String key = value.substring(i, eq).trim().toLowerCase(Locale.ROOT);
            i = eq + 1;
            String val;
            if (i < n && value.charAt(i) == '"') {
                StringBuilder b = new StringBuilder();
                i++;
                while (i < n && value.charAt(i) != '"') {
                    if (value.charAt(i) == '\\' && i + 1 < n) i++;
                    b.append(value.charAt(i++));
                }
                i++; // closing quote
                val = b.toString();
            } else {
                int comma = value.indexOf(',', i);
                if (comma < 0) comma = n;
                val = value.substring(i, comma).trim();
                i = comma;
            }
            if (!key.isEmpty()) out.put(key, val);
        }
        return out;
    }

    /** Which scheme a 401 offers: "digest", "ntlm", "basic", or null. */
    public static String schemeOf(String wwwAuthenticate) {
        if (wwwAuthenticate == null) return null;
        String v = wwwAuthenticate.toLowerCase(Locale.ROOT);
        if (v.contains("digest")) return "digest";
        if (v.contains("ntlm")) return "ntlm";
        if (v.contains("negotiate")) return "ntlm";
        if (v.contains("basic")) return "basic";
        return null;
    }

    /** The part of a (possibly multi-scheme) WWW-Authenticate for one scheme. */
    public static String challengeFor(String wwwAuthenticate, String scheme) {
        if (wwwAuthenticate == null) return null;
        String lower = wwwAuthenticate.toLowerCase(Locale.ROOT);
        int i = lower.indexOf(scheme);
        if (i < 0) return null;
        String rest = wwwAuthenticate.substring(i + scheme.length()).trim();
        // Cut at the next scheme keyword if another challenge follows.
        String rl = rest.toLowerCase(Locale.ROOT);
        for (String other : new String[]{"digest ", "basic ", "ntlm", "negotiate"}) {
            if (other.startsWith(scheme)) continue;
            int j = rl.indexOf(", " + other);
            if (j > 0) rest = rest.substring(0, j);
        }
        return rest;
    }

    /**
     * Builds the Authorization header for a Digest challenge.
     * cnonce/nc injectable for tests; pass null cnonce for a random one.
     */
    public static String digest(String method, String uri, String user, String pass,
                                Map<String, String> ch, String cnonce, int nc) {
        String realm = ch.getOrDefault("realm", "");
        String nonce = ch.getOrDefault("nonce", "");
        String opaque = ch.get("opaque");
        String algorithm = ch.getOrDefault("algorithm", "MD5");
        String qopRaw = ch.get("qop");
        String qop = null;
        if (qopRaw != null) {
            for (String q : qopRaw.split(",")) if (q.trim().equals("auth")) qop = "auth";
        }
        String hashAlgo = algorithm.toUpperCase(Locale.ROOT).startsWith("SHA-256")
                ? "SHA-256" : "MD5";
        boolean sess = algorithm.toLowerCase(Locale.ROOT).contains("-sess");
        if (cnonce == null) cnonce = randomHex(8);
        String ha1 = hash(hashAlgo, user + ":" + realm + ":" + (pass == null ? "" : pass));
        if (sess) ha1 = hash(hashAlgo, ha1 + ":" + nonce + ":" + cnonce);
        String ha2 = hash(hashAlgo, method + ":" + uri);
        String ncStr = String.format(Locale.ROOT, "%08x", nc);
        String response = qop != null
                ? hash(hashAlgo, ha1 + ":" + nonce + ":" + ncStr + ":" + cnonce + ":" + qop + ":" + ha2)
                : hash(hashAlgo, ha1 + ":" + nonce + ":" + ha2);
        StringBuilder b = new StringBuilder("Digest ");
        b.append("username=\"").append(user).append("\", ");
        b.append("realm=\"").append(realm).append("\", ");
        b.append("nonce=\"").append(nonce).append("\", ");
        b.append("uri=\"").append(uri).append("\", ");
        b.append("response=\"").append(response).append("\"");
        if (qop != null)
            b.append(", qop=").append(qop).append(", nc=").append(ncStr)
             .append(", cnonce=\"").append(cnonce).append("\"");
        b.append(", algorithm=").append(algorithm);
        if (opaque != null) b.append(", opaque=\"").append(opaque).append("\"");
        return b.toString();
    }

    private static String hash(String algo, String s) {
        return Checksum.hashHex(algo, s.getBytes(StandardCharsets.UTF_8));
    }

    static String randomHex(int bytes) {
        byte[] b = new byte[bytes];
        RNG.nextBytes(b);
        return Checksum.toHex(b);
    }

    // ----------------------------------------------------------------- NTLM
    // NTLMSSP flags: UNICODE | REQUEST_TARGET | NTLM | ALWAYS_SIGN |
    // EXTENDED_SESSIONSECURITY | TARGET_INFO | VERSION | 128 | KEY_EXCH | 56
    private static final int NTLM_FLAGS = 0x00000001 | 0x00000004 | 0x00000200
            | 0x00008000 | 0x00080000 | 0x00800000 | 0x02000000 | 0x20000000
            | 0x40000000 | 0x80000000;

    /** Type 1 (negotiate) message, base64 for "NTLM <...>" header. */
    public static String ntlmType1(String domain, String workstation) {
        byte[] dom = ascii(domain), ws = ascii(workstation);
        int headerLen = 32;
        byte[] msg = new byte[headerLen + dom.length + ws.length];
        putSignature(msg);
        put32(msg, 8, 1);
        put32(msg, 12, NTLM_FLAGS);
        putSecBuf(msg, 16, dom.length, headerLen);
        putSecBuf(msg, 24, ws.length, headerLen + dom.length);
        System.arraycopy(dom, 0, msg, headerLen, dom.length);
        System.arraycopy(ws, 0, msg, headerLen + dom.length, ws.length);
        return Base64.getEncoder().encodeToString(msg);
    }

    public static final class NtlmChallenge {
        public byte[] serverChallenge = new byte[8];
        public byte[] targetInfo = new byte[0];
        public int flags;
    }

    /** Parses a type 2 (challenge) message from base64. */
    public static NtlmChallenge parseType2(String base64) {
        byte[] msg = Base64.getDecoder().decode(base64.trim());
        if (msg.length < 48 || get32(msg, 8) != 2)
            throw new IllegalArgumentException("not an NTLM type 2 message");
        NtlmChallenge c = new NtlmChallenge();
        c.flags = get32(msg, 20);
        System.arraycopy(msg, 24, c.serverChallenge, 0, 8);
        int tiLen = get16(msg, 40), tiOff = get32(msg, 44);
        if (tiOff >= 0 && tiLen > 0 && tiOff <= msg.length - tiLen) {
            c.targetInfo = Arrays.copyOfRange(msg, tiOff, tiOff + tiLen);
        }
        return c;
    }

    /**
     * Type 3 (authenticate) message with NTLMv2 responses.
     * clientChallenge/timestamp injectable for tests (null = random/now).
     * User may be "DOMAIN\\user" or "user@domain".
     */
    public static String ntlmType3(String user, String pass, String domain,
                                   String workstation, NtlmChallenge ch,
                                   byte[] clientChallenge, long timestamp100ns) {
        String[] du = splitDomainUser(user, domain);
        domain = du[0]; user = du[1];
        if (clientChallenge == null) {
            clientChallenge = new byte[8];
            RNG.nextBytes(clientChallenge);
        }
        if (timestamp100ns == 0)
            timestamp100ns = (System.currentTimeMillis() + 11644473600000L) * 10000L;

        byte[] ntHash = md4(utf16le(pass == null ? "" : pass));
        byte[] ntHashV2 = hmacMd5(ntHash,
                utf16le(user.toUpperCase(Locale.ROOT) + domain));
        // LMv2
        byte[] lmResp = concat(hmacMd5(ntHashV2, concat(ch.serverChallenge, clientChallenge)),
                clientChallenge);
        // NTLMv2 blob
        byte[] blob = new byte[28 + ch.targetInfo.length + 4];
        blob[0] = 1; blob[1] = 1; // resp type + hi resp type
        put64(blob, 8, timestamp100ns);
        System.arraycopy(clientChallenge, 0, blob, 16, 8);
        System.arraycopy(ch.targetInfo, 0, blob, 28, ch.targetInfo.length);
        byte[] ntProof = hmacMd5(ntHashV2, concat(ch.serverChallenge, blob));
        byte[] ntResp = concat(ntProof, blob);
        // Session key (encrypted with RC4 under key-exchange key when KEY_EXCH)
        byte[] sessionBaseKey = hmacMd5(ntHashV2, ntProof);
        byte[] exportedKey = new byte[16];
        RNG.nextBytes(exportedKey);
        byte[] encKey = rc4(sessionBaseKey, exportedKey);

        byte[] domB = utf16le(domain), userB = utf16le(user), wsB = utf16le(workstation == null ? "" : workstation);
        int headerLen = 72; // incl. version (8) at offset 64
        int off = headerLen;
        byte[] msg = new byte[headerLen + lmResp.length + ntResp.length
                + domB.length + userB.length + wsB.length + encKey.length];
        putSignature(msg);
        put32(msg, 8, 3);
        putSecBuf(msg, 12, lmResp.length, off); off += lmResp.length;
        putSecBuf(msg, 20, ntResp.length, off); off += ntResp.length;
        putSecBuf(msg, 28, domB.length, off); off += domB.length;
        putSecBuf(msg, 36, userB.length, off); off += userB.length;
        putSecBuf(msg, 44, wsB.length, off); off += wsB.length;
        putSecBuf(msg, 52, encKey.length, off);
        put32(msg, 60, NTLM_FLAGS);
        msg[64] = 6; msg[65] = 1; // Windows 6.1 version, build 7601
        msg[66] = (byte) (7601 & 0xff); msg[67] = (byte) (7601 >> 8);
        msg[71] = 15; // NTLM revision
        int p = headerLen;
        for (byte[] part : new byte[][]{lmResp, ntResp, domB, userB, wsB, encKey}) {
            System.arraycopy(part, 0, msg, p, part.length);
            p += part.length;
        }
        return Base64.getEncoder().encodeToString(msg);
    }

    static String[] splitDomainUser(String user, String domain) {
        if (user == null) user = "";
        if (domain == null) domain = "";
        int bs = user.indexOf('\\');
        if (bs > 0) return new String[]{user.substring(0, bs), user.substring(bs + 1)};
        int at = user.indexOf('@');
        if (at > 0 && domain.isEmpty())
            return new String[]{user.substring(at + 1), user.substring(0, at)};
        return new String[]{domain, user};
    }

    // ------------------------------------------------------------ primitives
    public static byte[] md4(byte[] input) {
        // RFC 1320 MD4 (needed for the NT hash; not in JCA providers).
        long bitLen = (long) input.length * 8;
        int padded = ((input.length + 9 + 63) / 64) * 64;
        byte[] m = Arrays.copyOf(input, padded);
        m[input.length] = (byte) 0x80;
        for (int i = 0; i < 8; i++) m[padded - 8 + i] = (byte) (bitLen >>> (8 * i));
        int a = 0x67452301, b = (int) 0xefcdab89L, c = (int) 0x98badcfeL, d = 0x10325476;
        int[] x = new int[16];
        for (int off = 0; off < padded; off += 64) {
            for (int i = 0; i < 16; i++)
                x[i] = (m[off + 4 * i] & 0xff) | ((m[off + 4 * i + 1] & 0xff) << 8)
                        | ((m[off + 4 * i + 2] & 0xff) << 16) | ((m[off + 4 * i + 3] & 0xff) << 24);
            int aa = a, bb = b, cc = c, dd = d;
            int[] s1 = {3, 7, 11, 19};
            for (int i = 0; i < 16; i++) {
                int f = (b & c) | (~b & d);
                int t = rotl(a + f + x[i], s1[i % 4]);
                a = d; d = c; c = b; b = t;
            }
            int[] s2 = {3, 5, 9, 13};
            for (int i = 0; i < 16; i++) {
                int k = (i % 4) * 4 + i / 4;
                int f = (b & c) | (b & d) | (c & d);
                int t = rotl(a + f + x[k] + 0x5a827999, s2[i % 4]);
                a = d; d = c; c = b; b = t;
            }
            int[] s3 = {3, 9, 11, 15};
            int[] order = {0, 8, 4, 12, 2, 10, 6, 14, 1, 9, 5, 13, 3, 11, 7, 15};
            for (int i = 0; i < 16; i++) {
                int f = b ^ c ^ d;
                int t = rotl(a + f + x[order[i]] + 0x6ed9eba1, s3[i % 4]);
                a = d; d = c; c = b; b = t;
            }
            a += aa; b += bb; c += cc; d += dd;
        }
        byte[] out = new byte[16];
        int[] regs = {a, b, c, d};
        for (int i = 0; i < 4; i++)
            for (int j = 0; j < 4; j++) out[i * 4 + j] = (byte) (regs[i] >>> (8 * j));
        return out;
    }

    private static int rotl(int v, int s) { return (v << s) | (v >>> (32 - s)); }

    public static byte[] hmacMd5(byte[] key, byte[] data) {
        try {
            byte[] k = key.length > 64 ? MessageDigest.getInstance("MD5").digest(key) : key;
            byte[] ipad = new byte[64], opad = new byte[64];
            for (int i = 0; i < 64; i++) {
                byte kb = i < k.length ? k[i] : 0;
                ipad[i] = (byte) (kb ^ 0x36);
                opad[i] = (byte) (kb ^ 0x5c);
            }
            MessageDigest md = MessageDigest.getInstance("MD5");
            md.update(ipad); md.update(data);
            byte[] inner = md.digest();
            md.reset(); md.update(opad); md.update(inner);
            return md.digest();
        } catch (Exception e) { throw new IllegalStateException(e); }
    }

    static byte[] rc4(byte[] key, byte[] data) {
        int[] s = new int[256];
        for (int i = 0; i < 256; i++) s[i] = i;
        int j = 0;
        for (int i = 0; i < 256; i++) {
            j = (j + s[i] + (key[i % key.length] & 0xff)) & 0xff;
            int t = s[i]; s[i] = s[j]; s[j] = t;
        }
        byte[] out = new byte[data.length];
        int a = 0; j = 0;
        for (int n = 0; n < data.length; n++) {
            a = (a + 1) & 0xff;
            j = (j + s[a]) & 0xff;
            int t = s[a]; s[a] = s[j]; s[j] = t;
            out[n] = (byte) (data[n] ^ s[(s[a] + s[j]) & 0xff]);
        }
        return out;
    }

    private static byte[] utf16le(String s) { return s.getBytes(StandardCharsets.UTF_16LE); }
    private static byte[] ascii(String s) {
        return (s == null ? "" : s).getBytes(StandardCharsets.US_ASCII);
    }
    private static byte[] concat(byte[] a, byte[] b) {
        byte[] out = Arrays.copyOf(a, a.length + b.length);
        System.arraycopy(b, 0, out, a.length, b.length);
        return out;
    }
    private static void putSignature(byte[] m) {
        byte[] sig = "NTLMSSP\0".getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(sig, 0, m, 0, 8);
    }
    private static void put16(byte[] m, int off, int v) {
        m[off] = (byte) v; m[off + 1] = (byte) (v >> 8);
    }
    private static void put32(byte[] m, int off, int v) {
        for (int i = 0; i < 4; i++) m[off + i] = (byte) (v >> (8 * i));
    }
    private static void put64(byte[] m, int off, long v) {
        for (int i = 0; i < 8; i++) m[off + i] = (byte) (v >> (8 * i));
    }
    private static void putSecBuf(byte[] m, int off, int len, int bufOff) {
        put16(m, off, len); put16(m, off + 2, len); put32(m, off + 4, bufOff);
    }
    private static int get16(byte[] m, int off) {
        return (m[off] & 0xff) | ((m[off + 1] & 0xff) << 8);
    }
    private static int get32(byte[] m, int off) {
        int v = 0;
        for (int i = 0; i < 4; i++) v |= (m[off + i] & 0xff) << (8 * i);
        return v;
    }
}
