package com.sepehr.prism.core;

import java.io.*;
import java.security.MessageDigest;
import java.util.Locale;

/**
 * Expected-checksum handling (upstream model.rs: checksum as "algo:hex",
 * Properties dialog hint "md5:…, sha1:… or sha256:… — verified when the
 * download finishes"). A bare hex string is auto-detected by length:
 * 32=MD5, 40=SHA-1, 64=SHA-256. Verification streams the file.
 */
public final class Checksum {
    private Checksum() {}

    public static final class Expected {
        public String algo;   // MD5 | SHA-1 | SHA-256
        public String hex;    // lower-case
        @Override public String toString() {
            return algo.toLowerCase(Locale.ROOT).replace("-", "") + ":" + hex;
        }
    }

    /** Parses "sha256:ab12…", "MD5:…", or bare hex. Null if not a checksum. */
    public static Expected parse(String raw) {
        if (raw == null) return null;
        String s = raw.trim();
        if (s.isEmpty()) return null;
        String algo = null, hex = s;
        int colon = s.indexOf(':');
        if (colon > 0) {
            String a = s.substring(0, colon).trim().toLowerCase(Locale.ROOT).replace("-", "");
            if (a.equals("md5")) algo = "MD5";
            else if (a.equals("sha1")) algo = "SHA-1";
            else if (a.equals("sha256")) algo = "SHA-256";
            else return null;
            hex = s.substring(colon + 1).trim();
        }
        hex = hex.replaceAll("\\s+", "").toLowerCase(Locale.ROOT);
        if (!hex.matches("[0-9a-f]+")) return null;
        if (algo == null) {
            if (hex.length() == 32) algo = "MD5";
            else if (hex.length() == 40) algo = "SHA-1";
            else if (hex.length() == 64) algo = "SHA-256";
            else return null;
        } else {
            int want = algo.equals("MD5") ? 32 : algo.equals("SHA-1") ? 40 : 64;
            if (hex.length() != want) return null;
        }
        Expected e = new Expected();
        e.algo = algo; e.hex = hex;
        return e;
    }

    public static String hashHex(String algo, InputStream in) throws IOException {
        try {
            MessageDigest md = MessageDigest.getInstance(algo);
            byte[] buf = new byte[128 * 1024];
            int n;
            while ((n = in.read(buf)) >= 0) {
                if (n > 0) md.update(buf, 0, n);
            }
            return toHex(md.digest());
        } catch (IOException e) {
            throw e;
        } catch (Exception e) {
            throw new IOException(e);
        }
    }

    public static String hashHex(String algo, byte[] data) {
        try { return toHex(MessageDigest.getInstance(algo).digest(data)); }
        catch (Exception e) { throw new IllegalStateException(e); }
    }

    /** Streaming verify; returns the computed hex (compare with expected). */
    public static boolean verify(Expected expected, InputStream in) throws IOException {
        return expected != null && hashHex(expected.algo, in).equals(expected.hex);
    }

    public static String toHex(byte[] bytes) {
        StringBuilder b = new StringBuilder(bytes.length * 2);
        for (byte x : bytes) b.append(String.format(Locale.ROOT, "%02x", x & 0xff));
        return b.toString();
    }

    public static byte[] fromHex(String hex) {
        byte[] out = new byte[hex.length() / 2];
        for (int i = 0; i < out.length; i++)
            out[i] = (byte) Integer.parseInt(hex.substring(i * 2, i * 2 + 2), 16);
        return out;
    }
}
