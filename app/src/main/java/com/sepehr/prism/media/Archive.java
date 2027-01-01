package com.sepehr.prism.media;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.zip.*;

/**
 * Archive tools (upstream prism-core archive.rs + zipdir.rs + media/pack.rs):
 * ZIP creation, ZIP/TAR/TAR.GZ extraction in pure Java. Entry paths are
 * checked (zip-slip), links skipped, entry count and unpack ratio capped.
 * RAR/7z/tar.xz/tar.bz2/tar.zst are detected and reported as unsupported
 * on Android (no pure-Java decoder bundled) instead of faked.
 */
public final class Archive {
    private Archive() {}

    public static final long MAX_ENTRIES = 1_000_000;
    public static final long MAX_RATIO = 1000;
    public static final long MIN_BUDGET = 1L << 30;
    private static final long MAX_TAR_META_BYTES = 1024L * 1024L;
    private static final long PROGRESS_INTERVAL_MS = 100L;

    public enum Format { ZIP, TAR, TAR_GZ, SEVEN_Z, RAR, TAR_XZ, TAR_BZ2, TAR_ZST }

    public static final class Detected {
        public Format format;
        public String stem = "";
        public boolean supported() {
            return format == Format.ZIP || format == Format.TAR || format == Format.TAR_GZ;
        }
    }

    public static Detected detect(String name) {
        if (name == null) return null;
        String lower = name.toLowerCase(Locale.ROOT);
        String[][] endings = {
                {".tar.gz", "TAR_GZ"}, {".tgz", "TAR_GZ"},
                {".tar.xz", "TAR_XZ"}, {".txz", "TAR_XZ"},
                {".tar.bz2", "TAR_BZ2"}, {".tbz2", "TAR_BZ2"}, {".tbz", "TAR_BZ2"},
                {".tar.zst", "TAR_ZST"}, {".tar.zstd", "TAR_ZST"}, {".tzst", "TAR_ZST"},
                {".tar", "TAR"}, {".zip", "ZIP"}, {".7z", "SEVEN_Z"}, {".rar", "RAR"},
        };
        for (String[] e : endings) {
            if (lower.endsWith(e[0])) {
                Detected d = new Detected();
                d.format = Format.valueOf(e[1]);
                d.stem = name.substring(0, name.length() - e[0].length()).trim();
                if (d.stem.isEmpty() || d.stem.startsWith(".")) d.stem = "Extracted";
                return d;
            }
        }
        // split parts: name.zip.001 / name.7z.002 / name.part1.rar / name.r00
        if (lower.matches(".*\\.zip\\.\\d{3,}")) {
            Detected d = new Detected(); d.format = Format.ZIP;
            d.stem = stemOf(name.substring(0, lower.lastIndexOf(".zip.")));
            return d;
        }
        if (lower.matches(".*\\.7z\\.\\d{3,}")) {
            Detected d = new Detected(); d.format = Format.SEVEN_Z;
            d.stem = stemOf(name.substring(0, lower.lastIndexOf(".7z.")));
            return d;
        }
        if (lower.matches(".*\\.part\\d+\\.rar")) {
            Detected d = new Detected(); d.format = Format.RAR;
            d.stem = stemOf(name.substring(0, lower.lastIndexOf(".part")));
            return d;
        }
        if (lower.matches(".*\\.r\\d\\d")) {
            Detected d = new Detected(); d.format = Format.RAR;
            d.stem = stemOf(name.substring(0, name.length() - 4));
            return d;
        }
        return null;
    }

    private static String stemOf(String s) {
        s = s.trim();
        return s.isEmpty() || s.startsWith(".") ? "Extracted" : s;
    }

    public static boolean isArchiveName(String name) { return detect(name) != null; }

    public interface Progress {
        void onProgress(long doneBytes, long totalBytes, String entry);
        boolean cancelled();
    }

    public static final class Result {
        public long files, skipped, bytes;
    }

    /** Sanitize an entry path; null = skip (escapes the folder / link). */
    public static String safeEntryPath(String entry) {
        if (entry == null || entry.indexOf('\0') >= 0) return null;
        String p = entry.replace('\\', '/');
        // drop drive / root prefix like 7-Zip
        if (p.length() >= 2 && p.charAt(1) == ':') p = p.substring(2);
        while (p.startsWith("/")) p = p.substring(1);
        List<String> parts = new ArrayList<>();
        for (String part : p.split("/")) {
            if (part.isEmpty() || part.equals(".")) continue;
            if (part.equals("..")) return null;
            parts.add(part);
        }
        if (parts.isEmpty()) return null;
        return String.join("/", parts);
    }

    private static File uniqueFile(File dir, String relPath) {
        File f = new File(dir, relPath);
        if (!f.exists()) return f;
        String parent = f.getParent();
        String name = f.getName();
        int dot = name.lastIndexOf('.');
        String stem = dot > 0 ? name.substring(0, dot) : name;
        String ext = dot > 0 ? name.substring(dot) : "";
        for (int i = 2; i < 10000; i++) {
            File cand = new File(parent, stem + " (" + i + ")" + ext);
            if (!cand.exists()) return cand;
        }
        return f;
    }

    private static long budget(long archiveBytes) {
        if (archiveBytes <= 0) return MIN_BUDGET;
        if (archiveBytes > Long.MAX_VALUE / MAX_RATIO) return Long.MAX_VALUE;
        return Math.max(MIN_BUDGET, archiveBytes * MAX_RATIO);
    }

    // ------------------------------------------------------------- extract
    public static Result extractZip(InputStream in, long archiveBytes,
                                    File destDir, Progress progress) throws IOException {
        Result r = new Result();
        long limit = budget(archiveBytes);
        try (ZipInputStream zip = new ZipInputStream(
                new BufferedInputStream(in), StandardCharsets.UTF_8)) {
            ZipEntry entry;
            long count = 0;
            byte[] buf = new byte[64 * 1024];
            while ((entry = zip.getNextEntry()) != null) {
                if (++count > MAX_ENTRIES) throw new IOException("too many entries");
                if (progress != null && progress.cancelled())
                    throw new InterruptedIOException("cancelled");
                String rel = safeEntryPath(entry.getName());
                if (rel == null || entry.isDirectory()) {
                    if (rel == null) r.skipped++;
                    continue;
                }
                File out = uniqueFile(destDir, rel);
                if (out.getParentFile() != null) out.getParentFile().mkdirs();
                long lastProg = 0;
                try (OutputStream os = new BufferedOutputStream(new FileOutputStream(out))) {
                    int n;
                    while ((n = zip.read(buf)) >= 0) {
                        if (n == 0) continue;
                        os.write(buf, 0, n);
                        r.bytes += n;
                        if (r.bytes > limit)
                            throw new IOException("archive unpacks to too much");
                        if (progress != null) {
                            long now = System.currentTimeMillis();
                            if (now - lastProg >= PROGRESS_INTERVAL_MS) {
                                lastProg = now;
                                progress.onProgress(r.bytes, -1, rel);
                            }
                        }
                    }
                }
                if (progress != null) progress.onProgress(r.bytes, -1, rel);
                r.files++;
            }
        }
        return r;
    }

    /** TAR (ustar/pax/gnu longname) and TAR.GZ extraction. */
    public static Result extractTar(InputStream in, boolean gzip, long archiveBytes,
                                    File destDir, Progress progress) throws IOException {
        Result r = new Result();
        long limit = budget(archiveBytes);
        InputStream raw = new BufferedInputStream(in);
        if (gzip) raw = new GZIPInputStream(raw);
        byte[] header = new byte[512];
        byte[] buf = new byte[64 * 1024];
        String longName = null;
        long count = 0;
        long lastProg = 0;
        while (true) {
            int read = readFully(raw, header);
            if (read < 512) break;
            if (isZeroBlock(header)) break;
            String name = tarString(header, 0, 100);
            String prefix = tarString(header, 345, 155);
            if (!prefix.isEmpty()) name = prefix + "/" + name;
            long size = tarOctal(header, 124, 12);
            if (size < 0) throw new IOException("invalid negative tar entry size");
            char type = (char) header[156];
            if (type == 'L') { // GNU long name
                longName = new String(readTarData(raw, size, MAX_TAR_META_BYTES), StandardCharsets.UTF_8)
                        .replace("\0", "");
                continue;
            }
            if (type == 'x' || type == 'g') { // pax headers: skip, honour path=
                String pax = new String(readTarData(raw, size, MAX_TAR_META_BYTES), StandardCharsets.UTF_8);
                String path = paxPath(pax);
                if (path != null) longName = path;
                continue;
            }
            if (longName != null) { name = longName; longName = null; }
            if (++count > MAX_ENTRIES) throw new IOException("too many entries");
            if (progress != null && progress.cancelled())
                throw new InterruptedIOException("cancelled");
            boolean regular = type == '0' || type == 0 || type == '7';
            if (!regular) { // dirs, links, devices: skip (never create links)
                skipTarData(raw, size);
                if (type == '1' || type == '2') r.skipped++;
                continue;
            }
            String rel = safeEntryPath(name);
            if (rel == null) {
                skipTarData(raw, size);
                r.skipped++;
                continue;
            }
            File out = uniqueFile(destDir, rel);
            if (out.getParentFile() != null) out.getParentFile().mkdirs();
            long remaining = size;
            try (OutputStream os = new BufferedOutputStream(new FileOutputStream(out))) {
                while (remaining > 0) {
                    int n = raw.read(buf, 0, (int) Math.min(buf.length, remaining));
                    if (n < 0) throw new EOFException("truncated tar");
                    if (n == 0) continue;
                    os.write(buf, 0, n);
                    remaining -= n;
                    r.bytes += n;
                    if (r.bytes > limit)
                        throw new IOException("archive unpacks to too much");
                    if (progress != null) {
                        long now = System.currentTimeMillis();
                        if (now - lastProg >= PROGRESS_INTERVAL_MS) {
                            lastProg = now;
                            progress.onProgress(r.bytes, -1, rel);
                        }
                    }
                }
            }
            if (progress != null) progress.onProgress(r.bytes, -1, rel);
            skipPadding(raw, size);
            r.files++;
        }
        return r;
    }

    private static String paxPath(String pax) {
        // records: "<len> path=<value>\n"
        int i = 0;
        while (i < pax.length()) {
            int sp = pax.indexOf(' ', i);
            if (sp < 0) break;
            int len;
            try { len = Integer.parseInt(pax.substring(i, sp)); }
            catch (Exception e) { break; }
            if (len <= 0 || i + len > pax.length()) break;
            String record = pax.substring(sp + 1, i + len).trim();
            if (record.startsWith("path=")) return record.substring(5);
            i += len;
        }
        return null;
    }

    private static boolean isZeroBlock(byte[] h) {
        for (byte b : h) if (b != 0) return false;
        return true;
    }
    private static String tarString(byte[] h, int off, int len) {
        int end = off;
        while (end < off + len && h[end] != 0) end++;
        return new String(h, off, end - off, StandardCharsets.UTF_8).trim();
    }
    private static long tarOctal(byte[] h, int off, int len) throws IOException {
        // base-256 encoding for large sizes (negative values rejected)
        if ((h[off] & 0x80) != 0) {
            if ((h[off] & 0x40) != 0) throw new IOException("negative tar base-256 size");
            long v = h[off] & 0x7f;
            for (int i = off + 1; i < off + len; i++) {
                if (v > (Long.MAX_VALUE >>> 8)) throw new IOException("tar size overflow");
                v = (v << 8) | (h[i] & 0xff);
            }
            return v;
        }
        String s = tarString(h, off, len);
        if (s.isEmpty()) return 0;
        try {
            long v = Long.parseLong(s, 8);
            if (v < 0) throw new IOException("negative tar octal size");
            return v;
        } catch (NumberFormatException e) { return 0; }
    }
    private static int readFully(InputStream in, byte[] buf) throws IOException {
        int total = 0;
        while (total < buf.length) {
            int n = in.read(buf, total, buf.length - total);
            if (n < 0) break;
            total += n;
        }
        return total;
    }
    private static byte[] readTarData(InputStream in, long size, long maxBytes) throws IOException {
        if (size < 0 || size > maxBytes)
            throw new IOException("tar metadata entry too large: " + size);
        ByteArrayOutputStream out = new ByteArrayOutputStream((int) Math.min(size, 65536));
        long remaining = size;
        byte[] buf = new byte[8192];
        while (remaining > 0) {
            int n = in.read(buf, 0, (int) Math.min(buf.length, remaining));
            if (n < 0) break;
            if (n == 0) continue;
            out.write(buf, 0, n);
            remaining -= n;
        }
        skipPadding(in, size);
        return out.toByteArray();
    }
    private static void skipTarData(InputStream in, long size) throws IOException {
        long remaining = size;
        byte[] buf = new byte[8192];
        while (remaining > 0) {
            int n = in.read(buf, 0, (int) Math.min(buf.length, remaining));
            if (n < 0) break;
            remaining -= n;
        }
        skipPadding(in, size);
    }
    private static void skipPadding(InputStream in, long size) throws IOException {
        long pad = (512 - (size % 512)) % 512;
        while (pad > 0) {
            long skipped = in.skip(pad);
            if (skipped <= 0) {
                if (in.read() < 0) break;
                skipped = 1;
            }
            pad -= skipped;
        }
    }

    // ---------------------------------------------------------------- pack
    /** Already-compressed extensions stored as-is (upstream pack.rs). */
    public static boolean storedAsIs(String name) {
        String lower = name.toLowerCase(Locale.ROOT);
        for (String ext : new String[]{".zip", ".7z", ".rar", ".gz", ".xz", ".bz2",
                ".zst", ".mp3", ".mp4", ".mkv", ".webm", ".jpg", ".jpeg", ".png",
                ".webp", ".gif", ".flac", ".ogg", ".opus", ".m4a", ".apk", ".pdf"})
            if (lower.endsWith(ext)) return true;
        return false;
    }

    public static final class PackEntry {
        public File file;
        public String entryName;
        public PackEntry(File f, String n) { file = f; entryName = n; }
    }

    /** Expand files/folders into zip entries (folder contents keep the folder). */
    public static List<PackEntry> packEntries(List<File> inputs) {
        List<PackEntry> out = new ArrayList<>();
        for (File input : inputs) collect(input, input.getName(), out);
        return out;
    }

    private static void collect(File f, String entryName, List<PackEntry> out) {
        if (f.isDirectory()) {
            File[] children = f.listFiles();
            if (children == null || children.length == 0) {
                out.add(new PackEntry(f, entryName + "/"));
                return;
            }
            Arrays.sort(children, Comparator.comparing(File::getName));
            for (File child : children)
                collect(child, entryName + "/" + child.getName(), out);
        } else {
            out.add(new PackEntry(f, entryName));
        }
    }

    public static Result packZip(List<PackEntry> entries, OutputStream out,
                                 Progress progress) throws IOException {
        Result r = new Result();
        long total = 0;
        for (PackEntry e : entries) if (e.file.isFile()) total += e.file.length();
        try (ZipOutputStream zip = new ZipOutputStream(
                new BufferedOutputStream(out), StandardCharsets.UTF_8)) {
            byte[] buf = new byte[64 * 1024];
            for (PackEntry e : entries) {
                if (progress != null && progress.cancelled())
                    throw new InterruptedIOException("cancelled");
                ZipEntry entry = new ZipEntry(e.entryName);
                entry.setTime(e.file.lastModified());
                if (e.file.isFile() && storedAsIs(e.entryName)) {
                    entry.setMethod(ZipEntry.STORED);
                    entry.setSize(e.file.length());
                    entry.setCrc(crcOf(e.file));
                } else {
                    entry.setMethod(ZipEntry.DEFLATED);
                }
                zip.putNextEntry(entry);
                long lastProg = 0;
                if (e.file.isFile()) {
                    try (InputStream in = new BufferedInputStream(
                            new FileInputStream(e.file))) {
                        int n;
                        while ((n = in.read(buf)) >= 0) {
                            if (n == 0) continue;
                            zip.write(buf, 0, n);
                            r.bytes += n;
                            if (progress != null) {
                                long now = System.currentTimeMillis();
                                if (now - lastProg >= PROGRESS_INTERVAL_MS) {
                                    lastProg = now;
                                    progress.onProgress(r.bytes, total, e.entryName);
                                }
                            }
                        }
                    }
                    if (progress != null) progress.onProgress(r.bytes, total, e.entryName);
                    r.files++;
                }
                zip.closeEntry();
            }
        }
        return r;
    }

    private static long crcOf(File f) throws IOException {
        CRC32 crc = new CRC32();
        try (InputStream in = new BufferedInputStream(new FileInputStream(f))) {
            byte[] buf = new byte[64 * 1024];
            int n;
            while ((n = in.read(buf)) >= 0) {
                if (n > 0) crc.update(buf, 0, n);
            }
        }
        return crc.getValue();
    }

    /** List zip entries without extracting (upstream ZipContents). */
    public static List<String> listZip(InputStream in) throws IOException {
        List<String> out = new ArrayList<>();
        try (ZipInputStream zip = new ZipInputStream(
                new BufferedInputStream(in), StandardCharsets.UTF_8)) {
            ZipEntry e;
            while ((e = zip.getNextEntry()) != null) out.add(e.getName());
        }
        return out;
    }
}
