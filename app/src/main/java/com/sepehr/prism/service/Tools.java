package com.sepehr.prism.service;

import android.content.Context;
import android.system.Os;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import java.util.zip.*;

/**
 * Bundled video tools (Phase 4). Android W^X: executables cannot be
 * downloaded into app data and exec'd on modern Android, so ffmpeg,
 * ffprobe, Python and QuickJS ship inside the APK as native libraries
 * (lib/arm64-v8a/*.so, extractNativeLibs) and are exec'd from
 * nativeLibraryDir — the youtubedl-android layout. Their shared-library
 * payloads travel as libpython.zip.so / libffmpeg.zip.so (plain zips with
 * a .so name so the installer extracts them) and are unpacked once into
 * noBackupFilesDir/prism-tools/packages/{python,ffmpeg}; yt-dlp itself is
 * a Python zipapp asset copied next to them. Child processes get
 * LD_LIBRARY_PATH / PYTHONHOME / SSL_CERT_FILE like youtubedl-android.
 *
 * On-device exec is unverified until installed on a phone (this VM is
 * x86 and cannot run the arm64 binaries); packaging, ELF arch and hashes
 * are verified at build time.
 */
public final class Tools {
    private Tools() {}

    public static final String YTDLP_VERSION = "2025.11.12";
    public static final String PYTHON_VERSION = "3.12";
    public static final String FFMPEG_VERSION = "7.1 (libavcodec 61.19.101)";

    private static volatile boolean ready;
    private static final Object LOCK = new Object();

    public static File baseDir(Context ctx) {
        return new File(ctx.getNoBackupFilesDir(), "prism-tools");
    }
    public static File packagesDir(Context ctx) {
        return new File(baseDir(ctx), "packages");
    }
    public static String nativeDir(Context ctx) {
        return ctx.getApplicationInfo().nativeLibraryDir;
    }
    public static String ffmpegPath(Context ctx) {
        return new File(nativeDir(ctx), "libffmpeg.so").getAbsolutePath();
    }
    public static String ffprobePath(Context ctx) {
        return new File(nativeDir(ctx), "libffprobe.so").getAbsolutePath();
    }
    public static String pythonPath(Context ctx) {
        return new File(nativeDir(ctx), "libpython.so").getAbsolutePath();
    }
    public static String quickJsPath(Context ctx) {
        return new File(nativeDir(ctx), "libqjs.so").getAbsolutePath();
    }
    public static File ytdlpScript(Context ctx) {
        return new File(packagesDir(ctx), "yt-dlp/yt-dlp");
    }
    public static File workDir(Context ctx, long itemId) {
        File dir = new File(baseDir(ctx), "work/" + itemId);
        dir.mkdirs();
        return dir;
    }

    public static boolean bundled(Context ctx) {
        return new File(ffmpegPath(ctx)).exists()
                && new File(pythonPath(ctx)).exists()
                && new File(nativeDir(ctx), "libffmpeg.zip.so").exists()
                && new File(nativeDir(ctx), "libpython.zip.so").exists();
    }

    /** Unpack payloads once (marker = zip size, like youtubedl-android). */
    public static void ensure(Context ctx) throws IOException {
        if (ready) return;
        synchronized (LOCK) {
            if (ready) return;
            if (!bundled(ctx))
                throw new IOException("bundled ffmpeg/python not in this APK");
            unpack(ctx, "libpython.zip.so", new File(packagesDir(ctx), "python"));
            unpack(ctx, "libffmpeg.zip.so", new File(packagesDir(ctx), "ffmpeg"));
            File script = ytdlpScript(ctx);
            File marker = new File(script.getParentFile(), ".version");
            String want = YTDLP_VERSION;
            if (!script.exists() || !want.equals(readText(marker))) {
                script.getParentFile().mkdirs();
                try (InputStream in = ctx.getAssets().open("ytdlp");
                     OutputStream out = new BufferedOutputStream(
                             new FileOutputStream(script))) {
                    copy(in, out);
                }
                writeText(marker, want);
            }
            ready = true;
        }
    }

    private static void unpack(Context ctx, String zipName, File dest)
            throws IOException {
        File zip = new File(nativeDir(ctx), zipName);
        File marker = new File(dest, ".unpacked-" + zip.length());
        if (marker.exists()) return;
        deleteTree(dest);
        dest.mkdirs();
        // First pass: entry names, so symlink payloads (small text files
        // whose content is a sibling name) can be recreated as symlinks.
        Set<String> names = new HashSet<>();
        try (ZipFile zf = new ZipFile(zip)) {
            Enumeration<? extends ZipEntry> e = zf.entries();
            while (e.hasMoreElements()) names.add(e.nextElement().getName());
        }
        String destCanon = dest.getCanonicalPath() + File.separator;
        try (ZipInputStream zin = new ZipInputStream(
                new BufferedInputStream(new FileInputStream(zip)))) {
            ZipEntry entry;
            byte[] buf = new byte[64 * 1024];
            while ((entry = zin.getNextEntry()) != null) {
                String name = entry.getName();
                if (name.startsWith("/") || name.contains("..")) continue;
                File out = new File(dest, name);
                String outCanon = out.getCanonicalPath();
                if (!outCanon.startsWith(destCanon)
                        && !outCanon.equals(dest.getCanonicalPath())) continue;
                if (entry.isDirectory()) { out.mkdirs(); continue; }
                if (out.getParentFile() != null) out.getParentFile().mkdirs();
                if (entry.getSize() >= 0 && entry.getSize() < 256) {
                    byte[] data = readAll(zin, buf);
                    String target = new String(data, StandardCharsets.UTF_8).trim();
                    String sibling = name.contains("/")
                            ? name.substring(0, name.lastIndexOf('/') + 1) + target
                            : target;
                    if (!target.isEmpty() && !target.contains("\n")
                            && !target.startsWith("/") && !target.contains("..")
                            && names.contains(sibling)) {
                        File resolved = new File(out.getParentFile(), target);
                        if (resolved.getCanonicalPath().startsWith(destCanon)) {
                            try {
                                Os.symlink(target, out.getAbsolutePath());
                                continue;
                            } catch (Exception ignored) {}
                        }
                    }
                    try (OutputStream os = new BufferedOutputStream(
                            new FileOutputStream(out))) {
                        os.write(data);
                    }
                } else {
                    try (OutputStream os = new BufferedOutputStream(
                            new FileOutputStream(out))) {
                        int n;
                        while ((n = zin.read(buf)) >= 0) {
                            if (n > 0) os.write(buf, 0, n);
                        }
                    }
                }
                out.setExecutable(true, false);
                out.setReadable(true, false);
            }
        }
        writeText(marker, String.valueOf(zip.length()));
    }

    public static Map<String, String> environment(Context ctx) {
        Map<String, String> env = new LinkedHashMap<>();
        File python = new File(packagesDir(ctx), "python");
        File ffmpeg = new File(packagesDir(ctx), "ffmpeg");
        env.put("LD_LIBRARY_PATH",
                new File(python, "usr/lib").getAbsolutePath() + ":"
                        + new File(ffmpeg, "usr/lib").getAbsolutePath() + ":"
                        + nativeDir(ctx));
        env.put("PYTHONHOME", new File(python, "usr").getAbsolutePath());
        env.put("SSL_CERT_FILE",
                new File(python, "usr/etc/tls/cert.pem").getAbsolutePath());
        env.put("TMPDIR", ctx.getCacheDir().getAbsolutePath());
        env.put("HOME", baseDir(ctx).getAbsolutePath());
        env.put("PYTHONUTF8", "1");
        env.put("PYTHONIOENCODING", "utf-8");
        env.put("PATH", nativeDir(ctx) + ":/system/bin");
        return env;
    }

    public interface LineListener { void onLine(String line, boolean stderr); }

    public static final class Result {
        public int exitCode = -1;
        public String stdout = "", stderrTail = "";
        public boolean cancelled;
    }

    /** A running child process; cancel destroys it (whole tree best effort). */
    public static final class Running {
        public final Process process;
        private volatile boolean cancelled;
        Running(Process p) { process = p; }
        public void cancel() {
            cancelled = true;
            try { process.destroy(); } catch (Exception ignored) {}
            // Give ffmpeg a moment, then force.
            Thread killer = new Thread(() -> {
                try { Thread.sleep(1500); } catch (Exception ignored) {}
                try { process.destroyForcibly(); } catch (Exception ignored) {}
            }, "prism-kill-child");
            killer.setDaemon(true);
            killer.start();
        }
        public boolean cancelled() { return cancelled; }
    }

    public static Running start(Context ctx, List<String> argv, File cwd,
                                LineListener listener,
                                java.util.function.Consumer<Result> done)
            throws IOException {
        ensure(ctx);
        ProcessBuilder pb = new ProcessBuilder(argv);
        if (cwd != null) pb.directory(cwd);
        pb.environment().putAll(environment(ctx));
        Process process = pb.start();
        Running running = new Running(process);
        StringBuilder stdout = new StringBuilder();
        StringBuilder stderr = new StringBuilder();
        Thread outThread = gobble(process.getInputStream(), false,
                listener, stdout);
        Thread errThread = gobble(process.getErrorStream(), true,
                listener, stderr);
        new Thread(() -> {
            Result r = new Result();
            try {
                r.exitCode = process.waitFor();
                outThread.join(2000);
                errThread.join(2000);
            } catch (Exception e) {
                r.exitCode = -1;
            }
            r.cancelled = running.cancelled();
            synchronized (stdout) { r.stdout = stdout.toString(); }
            synchronized (stderr) {
                String s = stderr.toString();
                r.stderrTail = s.length() > 4000 ? s.substring(s.length() - 4000) : s;
            }
            done.accept(r);
        }).start();
        return running;
    }

    private static Thread gobble(InputStream in, boolean isErr,
                                 LineListener listener, StringBuilder sink) {
        Thread t = new Thread(() -> {
            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(in, StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    synchronized (sink) {
                        if (sink.length() < 4_000_000)
                            sink.append(line).append('\n');
                    }
                    if (listener != null) listener.onLine(line, isErr);
                }
            } catch (Exception ignored) {}
        });
        t.setDaemon(true);
        t.start();
        return t;
    }

    /** Synchronous run for probes (blocks the calling thread). */
    public static Result runSync(Context ctx, List<String> argv, File cwd,
                                 LineListener listener) throws IOException {
        CountDownLatch latch = new CountDownLatch(1);
        Result[] box = new Result[1];
        Running running = start(ctx, argv, cwd, listener, r -> { box[0] = r; latch.countDown(); });
        try { latch.await(); }
        catch (InterruptedException e) {
            running.cancel();
            Thread.currentThread().interrupt();
        }
        return box[0] != null ? box[0] : new Result();
    }

    public static List<String> ytdlpArgv(Context ctx, List<String> args) {
        List<String> argv = new ArrayList<>();
        argv.add(pythonPath(ctx));
        argv.add(ytdlpScript(ctx).getAbsolutePath());
        argv.addAll(args);
        return argv;
    }

    public static List<String> ffmpegArgv(Context ctx, List<String> args) {
        List<String> argv = new ArrayList<>();
        argv.add(ffmpegPath(ctx));
        argv.addAll(args);
        return argv;
    }

    public static List<String> ffprobeArgv(Context ctx, List<String> args) {
        List<String> argv = new ArrayList<>();
        argv.add(ffprobePath(ctx));
        argv.addAll(args);
        return argv;
    }

    // ---------------------------------------------------------------- misc
    static void copy(InputStream in, OutputStream out) throws IOException {
        byte[] buf = new byte[64 * 1024];
        int n;
        while ((n = in.read(buf)) >= 0) {
            if (n > 0) out.write(buf, 0, n);
        }
    }
    private static byte[] readAll(InputStream in, byte[] buf) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        int n;
        while ((n = in.read(buf)) >= 0) {
            if (n > 0) out.write(buf, 0, n);
        }
        return out.toByteArray();
    }
    private static String readText(File f) {
        try {
            return new String(java.nio.file.Files.readAllBytes(f.toPath()),
                    StandardCharsets.UTF_8).trim();
        } catch (Exception e) { return ""; }
    }
    private static void writeText(File f, String text) throws IOException {
        if (f.getParentFile() != null) f.getParentFile().mkdirs();
        java.nio.file.Files.write(f.toPath(), text.getBytes(StandardCharsets.UTF_8));
    }
    public static void deleteTree(File f) {
        if (f == null || !f.exists()) return;
        if (f.isDirectory()) {
            File[] children = f.listFiles();
            if (children != null) for (File c : children) deleteTree(c);
        }
        f.delete();
    }
}
