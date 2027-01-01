package com.sepehr.prism.service;

import android.content.Context;
import android.net.Uri;
import android.provider.DocumentsContract;
import com.sepehr.prism.core.*;
import com.sepehr.prism.data.*;
import com.sepehr.prism.data.Models.*;
import com.sepehr.prism.engine.*;
import com.sepehr.prism.media.*;
import com.sepehr.prism.proto.Proto;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;

/**
 * Phase 4 runners: video/MP3 jobs (kind=video) and media/archive tool
 * jobs (kind=media), sharing the download list/queues/notifications with
 * every other kind. Work happens in a per-item directory under
 * noBackupFilesDir; finished files are published to Download/Prism (or the
 * chosen SAF folder) by Manager.publishFile.
 *
 * Pause/resume: the accelerated download stage resumes from persisted
 * engine segments; yt-dlp resumes its own .part files in the work dir;
 * an ffmpeg stage is cancelled and restarted from the beginning of that
 * stage (documented, like upstream post-processing).
 */
public final class MediaJobs {
    private MediaJobs() {}

    static Map<String, Object> stateOf(DownloadItem item) {
        try {
            if (item.protoState != null && item.protoState.trim().startsWith("{"))
                return Json.parseObject(item.protoState);
        } catch (Exception ignored) {}
        return new LinkedHashMap<>();
    }

    static String stateJson(Map<String, Object> state) { return Json.write(state); }

    abstract static class Base implements Runner {
        final Context ctx;
        final Manager manager;
        final DownloadItem item;
        final Proto.Events events;
        final List<RateLimiter> limiters;
        volatile boolean running, paused;
        volatile long downloadedBytes, totalBytes = -1, speed;
        volatile int conns;
        Thread thread;
        volatile Tools.Running child;
        volatile DownloadEngine engine;

        Base(Manager manager, DownloadItem item, List<RateLimiter> limiters,
             Proto.Events events) {
            this.manager = manager;
            this.ctx = manager.context();
            this.item = item;
            this.limiters = limiters;
            this.events = events;
        }

        @Override public void start() {
            running = true;
            thread = new Thread(() -> {
                try {
                    run();
                } catch (InterruptedException e) {
                    events.onPaused(item.protoState);
                } catch (Exception e) {
                    if (paused) events.onPaused(item.protoState);
                    else events.onFailed(shortError(e));
                } finally {
                    running = false;
                    events.onStopped();
                }
            }, "prism-" + item.kind + "-" + item.id);
            thread.setDaemon(true);
            thread.start();
        }

        protected abstract void run() throws Exception;

        @Override public void pause() {
            paused = true;
            if (engine != null) engine.pause();
            if (child != null) child.cancel();
        }
        @Override public boolean isPausing() { return paused; }
        @Override public void cancel() { pause(); }
        @Override public void join(long timeoutMs) throws InterruptedException {
            if (thread != null) thread.join(timeoutMs);
        }
        @Override public boolean isRunning() { return running; }
        @Override public long downloaded() { return downloadedBytes; }
        @Override public long speedBps() { return speed; }
        @Override public int activeConnections() { return conns; }
        @Override public void setSpeedLimit(long bps) {
            if (engine != null) engine.setSpeedLimit(bps);
        }

        void checkPaused() throws InterruptedException {
            if (paused) throw new InterruptedException("paused");
        }

        void progress(long done, long total) {
            downloadedBytes = done;
            if (total > 0) totalBytes = total;
            events.onProgress(done, totalBytes, speed, conns, 0);
        }

        /** Percent-style progress for ffmpeg stages (total = 100). */
        void percent(double pct) {
            progress(Math.max(0, Math.min(100, Math.round(pct))), 100);
        }

        Tools.Result runTool(List<String> argv, File cwd,
                             Tools.LineListener listener) throws Exception {
            CountDownLatch latch = new CountDownLatch(1);
            Tools.Result[] box = new Tools.Result[1];
            Tools.Running proc = Tools.start(ctx, argv, cwd, listener,
                    r -> { box[0] = r; latch.countDown(); });
            child = proc;
            try {
                latch.await();
            } catch (InterruptedException e) {
                proc.cancel();
                throw e;
            } finally {
                child = null;
            }
            checkPaused();
            return box[0];
        }

        void runFfmpeg(List<String> args, File cwd, double durationSec,
                       String stage) throws Exception {
            Tools.Result r = runTool(Tools.ffmpegArgv(ctx, args), cwd,
                    (line, err) -> {
                        double sec = Ffmpeg.progressSeconds(line);
                        if (sec >= 0 && durationSec > 0)
                            percent(Math.min(99, sec * 100 / durationSec));
                    });
            if (r.exitCode != 0)
                throw new IOException(stage + " failed (ffmpeg "
                        + r.exitCode + "): " + tail(r.stderrTail));
        }

        String tail(String s) {
            if (s == null) return "";
            String[] lines = s.trim().split("\n");
            return lines.length == 0 ? "" : lines[lines.length - 1];
        }

        String shortError(Exception e) {
            String m = e.getMessage();
            return m == null || m.isEmpty() ? e.toString() : m;
        }

        YtDlp.Context ytContext() throws IOException {
            YtDlp.Context c = new YtDlp.Context();
            DownloadEngine.Request req = manager.buildRequest(item, null);
            c.cookies = item.cookies;
            c.referer = item.referer;
            c.userAgent = req.userAgent == null ? "" : req.userAgent;
            c.headers = req.headers;
            c.proxy = req.proxy;
            c.ffmpegDir = Tools.nativeDir(ctx);
            c.jsRuntimePath = Tools.quickJsPath(ctx);
            if (!item.cookies.isEmpty()) {
                File cookieFile = new File(Tools.workDir(ctx, item.id),
                        "cookies.txt");
                java.nio.file.Files.write(cookieFile.toPath(),
                        YtDlp.cookieFileContent(item.url, item.cookies)
                                .getBytes(StandardCharsets.UTF_8));
                c.cookieFile = cookieFile.getAbsolutePath();
            }
            return c;
        }
    }

    // ============================================================== video
    public static final class VideoRunner extends Base {
        public VideoRunner(Manager m, DownloadItem item,
                           List<RateLimiter> limiters, Proto.Events events) {
            super(m, item, limiters, events);
        }

        @Override protected void run() throws Exception {
            Tools.ensure(ctx);
            Map<String, Object> state = stateOf(item);
            YtDlp.Options opts = optionsFrom(state);
            File work = Tools.workDir(ctx, item.id);
            try {
                // Fresh probe: stream URLs are short-lived.
                Tools.Result probe = runTool(Tools.ytdlpArgv(ctx,
                        YtDlp.probeArgs(ytContext(), item.url, false)), work, null);
                if (probe.exitCode != 0)
                    throw new IOException("yt-dlp probe failed: " + tail(probe.stderrTail));
                Video.Info info = Video.parse(probe.stdout);
                if (info.playlist) throw new IOException("playlist entry expected");
                if (info.hasDrm) throw new IOException("DRM-protected video");
                List<Video.Choice> choices = Video.choices(info, opts.container,
                        Json.str(state, "preferredCodec", ""));
                if (choices.isEmpty()) throw new IOException("no downloadable formats");
                Video.Choice choice = pickChoice(choices, state);
                item.totalSize = choice.estSize;
                events.onProbed(choice.estSize, true);

                boolean whole = opts.sectionStart < 0;
                boolean accelerated = Json.bool(state, "accelerate", true)
                        && choice.accelerable && whole
                        && !opts.sponsorblock.equals("remove")
                        && !info.isLive;
                File output = null;
                List<File> sidecars = new ArrayList<>();
                if (accelerated) {
                    try {
                        output = accelerated(info, choice, opts, state, work, sidecars);
                    } catch (InterruptedException e) {
                        throw e;
                    } catch (Exception e) {
                        // Upstream plan_ytdlp_forced fallback (e.g. 403).
                        output = null;
                        sidecars.clear();
                    }
                }
                if (output == null) {
                    output = viaYtDlp(info, choice, opts, state, work, sidecars);
                }
                checkPaused();
                String outName = output.getName();
                item.fileName = outName;
                String subFolder = Json.str(state, "playlistFolder", "");
                String uri = manager.publishFile(item, output, outName, subFolder);
                String mainSavePath = item.savePath;
                item.targetUri = uri;
                for (File side : sidecars) {
                    if (side.exists() && !side.equals(output)) {
                        String sideUri = manager.publishFile(
                                item, side, side.getName(), subFolder);
                        if (item.extraUri == null || item.extraUri.isEmpty())
                            item.extraUri = sideUri;
                    }
                }
                item.savePath = mainSavePath;
                long size = output.length();
                item.totalSize = size;
                downloadedBytes = size;
                Tools.deleteTree(work);
                events.onCompleted(size);
            } finally {
                File cookieFile = new File(work, "cookies.txt");
                if (cookieFile.exists()) cookieFile.delete();
            }
        }

        private Video.Choice pickChoice(List<Video.Choice> choices,
                                        Map<String, Object> state) {
            String wantId = Json.str(state, "choiceId", "");
            for (Video.Choice c : choices) if (c.id.equals(wantId)) return c;
            int idx = Video.defaultChoice(choices,
                    (int) Json.num(state, "preferredHeight", 1080),
                    Json.bool(state, "audioOnly", false),
                    Json.str(state, "audioFormat", "m4a"));
            return choices.get(Math.max(0, idx));
        }

        private YtDlp.Options optionsFrom(Map<String, Object> state) {
            YtDlp.Options o = new YtDlp.Options();
            o.container = Json.str(state, "container", "mp4");
            o.audioFormat = Json.str(state, "audioFormat", "m4a");
            o.mp3BitrateKbps = (int) Json.num(state, "mp3BitrateKbps", 320);
            o.embedSubtitles = Json.bool(state, "embedSubtitles", false);
            o.writeSubtitles = Json.bool(state, "writeSubtitles", false);
            o.autoSubtitles = Json.bool(state, "autoSubtitles", false);
            o.subLangs = Json.str(state, "subLangs", "en.*");
            o.subtitleFormat = Json.str(state, "subtitleFormat", "srt");
            o.embedThumbnail = Json.bool(state, "embedThumbnail", true);
            o.writeThumbnail = Json.bool(state, "writeThumbnail", false);
            o.embedMetadata = Json.bool(state, "embedMetadata", true);
            o.embedChapters = Json.bool(state, "embedChapters", true);
            o.sponsorblock = Json.str(state, "sponsorblock", "off");
            String cats = Json.str(state, "sponsorCategories",
                    "sponsor,selfpromo,interaction");
            o.sponsorCategories = new ArrayList<>();
            for (String c : cats.split(",")) if (!c.trim().isEmpty())
                o.sponsorCategories.add(c.trim());
            o.fileTemplate = Json.str(state, "fileTemplate",
                    "%(title)s [%(id)s].%(ext)s");
            o.sectionStart = Json.num(state, "sectionStart", -1);
            o.sectionEnd = Json.num(state, "sectionEnd", -1);
            return o;
        }

        /** Multi-connection download of direct formats + ffmpeg post. */
        private File accelerated(Video.Info info, Video.Choice choice,
                                 YtDlp.Options opts, Map<String, Object> state,
                                 File work, List<File> sidecars) throws Exception {
            int playlistIndex = (int) Json.num(state, "playlistIndex", 0);
            String playlistTitle = Json.str(state, "playlistTitle", "");
            boolean audioOnly = choice.kind.equals("audio");
            String ext = audioOnly ? choice.audioFormat : opts.container;
            String outName = Video.renderTemplate(opts.fileTemplate, info, ext,
                    playlistIndex, playlistTitle);
            if (Json.bool(state, "numberPlaylist", false) && playlistIndex > 0)
                outName = String.format(Locale.ROOT, "%02d - %s",
                        playlistIndex, outName);
            int stemEnd = outName.length() - ext.length() - 1;
            String stem = stemEnd > 0 ? outName.substring(0, stemEnd) : outName;

            Video.Format videoFmt = info.formatById(
                    !choice.formatId.isEmpty() ? choice.formatId : choice.videoFormatId);
            Video.Format audioFmt = info.formatById(choice.audioFormatId);
            if (audioOnly) videoFmt = null;
            if (!audioOnly && videoFmt == null)
                throw new IOException("video format gone after re-probe");
            if (audioOnly && audioFmt == null)
                throw new IOException("audio format gone after re-probe");

            long estTotal = Math.max(1, choice.estSize);
            long[] doneBase = {0};
            File videoFile = null, audioFile = null;
            if (videoFmt != null) {
                videoFile = new File(work, "video." + videoFmt.ext);
                downloadStream(videoFmt, videoFile, state, "video",
                        doneBase, estTotal);
                doneBase[0] += videoFile.length();
            }
            if (audioFmt != null && (audioOnly || choice.formatId.isEmpty())) {
                audioFile = new File(work, "audio." + audioFmt.ext);
                downloadStream(audioFmt, audioFile, state, "audio",
                        doneBase, estTotal);
                doneBase[0] += audioFile.length();
            }
            // Subtitles + thumbnail (optional streams).
            List<Video.Subtitle> subs = (opts.embedSubtitles || opts.writeSubtitles)
                    ? Video.pickSubtitles(info, opts.subLangs, opts.autoSubtitles)
                    : new ArrayList<>();
            List<File> subFiles = new ArrayList<>();
            List<String> subLangs = new ArrayList<>();
            for (Video.Subtitle s : subs) {
                try {
                    File f = new File(work, "sub." + s.lang + "." + s.ext);
                    fetchToFile(s.url, f);
                    if (opts.subtitleFormat.equals("srt") && !s.ext.equals("srt")) {
                        File srt = new File(work, "sub." + s.lang + ".srt");
                        runFfmpeg(Arrays.asList("-hide_banner", "-nostdin", "-y",
                                "-i", f.getAbsolutePath(), srt.getAbsolutePath()),
                                work, 0, "subtitle convert");
                        f = srt;
                    }
                    subFiles.add(f);
                    subLangs.add(s.lang);
                    if (opts.writeSubtitles) {
                        File side = new File(work, stem + "." + s.lang + "."
                                + (opts.subtitleFormat.equals("srt")
                                        ? "srt" : s.ext));
                        copyFile(f, side);
                        sidecars.add(side);
                    }
                } catch (Exception ignored) { /* optional */ }
            }
            File thumb = null;
            if ((opts.embedThumbnail || opts.writeThumbnail)
                    && !info.thumbnail.isEmpty()) {
                try {
                    File raw = new File(work, "thumb.src");
                    fetchToFile(info.thumbnail, raw);
                    thumb = new File(work, "thumb.jpg");
                    runFfmpeg(Arrays.asList("-hide_banner", "-nostdin", "-y",
                            "-i", raw.getAbsolutePath(), "-frames:v", "1",
                            thumb.getAbsolutePath()), work, 0, "thumbnail");
                    if (opts.writeThumbnail) {
                        File side = new File(work, stem + ".jpg");
                        copyFile(thumb, side);
                        sidecars.add(side);
                    }
                } catch (Exception ignored) { thumb = null; }
            }
            // Chapters (+ SponsorBlock mark overlay fetched ourselves).
            List<Video.Chapter> chapters = opts.embedChapters
                    ? new ArrayList<>(info.chapters) : new ArrayList<>();
            if (opts.sponsorblock.equals("mark") && !info.id.isEmpty()) {
                try {
                    List<SponsorBlock.Segment> segs = fetchSponsorSegments(
                            info.id, opts.sponsorCategories);
                    if (!segs.isEmpty())
                        chapters = SponsorBlock.mergeIntoChapters(
                                chapters, segs, info.duration);
                } catch (Exception ignored) {}
            }
            File metaFile = null;
            if (opts.embedMetadata || !chapters.isEmpty()) {
                metaFile = new File(work, "metadata.ffmeta");
                String text = Ffmpeg.ffmetadata(info.title,
                        info.uploader.isEmpty() ? info.channel : info.uploader,
                        info.uploadDate, info.webpageUrl, info.description,
                        chapters);
                java.nio.file.Files.write(metaFile.toPath(),
                        text.getBytes(StandardCharsets.UTF_8));
            }
            File output = new File(work, outName);
            percent(95);
            if (audioOnly) {
                runFfmpeg(Ffmpeg.audioArgs(audioFile.getAbsolutePath(),
                        audioFmt.acodec, choice.audioFormat,
                        choice.audioFormat.equals("mp3") ? opts.mp3BitrateKbps : 0,
                        opts.embedThumbnail && thumb != null
                                ? thumb.getAbsolutePath() : null,
                        metaFile == null ? null : metaFile.getAbsolutePath(),
                        output.getAbsolutePath()),
                        work, info.duration, "audio convert");
            } else {
                Ffmpeg.MuxSpec spec = new Ffmpeg.MuxSpec();
                spec.videoPath = videoFile.getAbsolutePath();
                spec.audioPath = audioFile == null ? null
                        : audioFile.getAbsolutePath();
                if (opts.embedSubtitles) {
                    for (File f : subFiles) spec.subtitlePaths.add(f.getAbsolutePath());
                    spec.subtitleLangs = subLangs;
                }
                spec.thumbnailPath = opts.embedThumbnail && thumb != null
                        ? thumb.getAbsolutePath() : null;
                spec.metadataPath = metaFile == null ? null
                        : metaFile.getAbsolutePath();
                spec.container = opts.container;
                spec.outputPath = output.getAbsolutePath();
                runFfmpeg(Ffmpeg.muxArgs(spec), work, info.duration, "merge");
            }
            if (!output.exists() || output.length() == 0)
                throw new IOException("post-processing produced no file");
            return output;
        }

        private void downloadStream(Video.Format fmt, File dest,
                                    Map<String, Object> state, String key,
                                    long[] doneBase, long estTotal) throws Exception {
            DownloadEngine.Request req = manager.buildRequest(item, null);
            req.url = fmt.url;
            req.connections = Math.max(1, Math.min(8, item.connections));
            req.speedLimit = item.speedLimit;
            req.extraLimiters = limiters;
            req.mirrors = new ArrayList<>();
            if (!fmt.httpHeaders.isEmpty()) {
                req.headers = new LinkedHashMap<>(fmt.httpHeaders);
                String ua = fmt.httpHeaders.get("User-Agent");
                if (ua != null) req.userAgent = ua;
            }
            if (!fmt.cookies.isEmpty()) req.cookies = fmt.cookies;
            String segKey = key + "Segments";
            String savedSegs = Json.str(state, segKey, "");
            if (!savedSegs.isEmpty() && dest.exists() && dest.length() > 0) {
                DownloadEngine.ResumeState r = new DownloadEngine.ResumeState();
                r.segments = DownloadEngine.ResumeState.parseSegments(savedSegs);
                r.totalSize = fmt.estSize(0);
                r.resumable = true;
                req.resume = r;
            }
            CountDownLatch latch = new CountDownLatch(1);
            String[] error = {null};
            boolean[] wasPaused = {false};
            Sink sink = fileSink(dest);
            DownloadEngine localEngine = new DownloadEngine(req, sink, new DownloadEngine.Listener() {
                @Override public void onProbed(DownloadEngine.ProbeInfo p) {}
                @Override public void onProgress(long done, long total,
                                                 long speedBps, int c) {
                    speed = speedBps; conns = c;
                    progress(doneBase[0] + done, estTotal);
                }
                @Override public void onCheckpoint(DownloadEngine.ResumeState s) {
                    synchronized (manager) {
                        state.put(segKey, s.serializeSegments());
                        item.protoState = stateJson(state);
                        manager.db().updateProtoCheckpoint(
                                item.id, item.protoState, item.downloaded, item.totalSize);
                    }
                }
                @Override public void onCompleted(long total) { latch.countDown(); }
                @Override public void onPaused(DownloadEngine.ResumeState s) {
                    synchronized (manager) {
                        state.put(segKey, s.serializeSegments());
                        item.protoState = stateJson(state);
                        manager.db().updateProtoCheckpoint(
                                item.id, item.protoState, item.downloaded, item.totalSize);
                    }
                    wasPaused[0] = true;
                    latch.countDown();
                }
                @Override public void onFailed(String e, boolean fatal) {
                    error[0] = e;
                    latch.countDown();
                }
            });
            engine = localEngine;
            try {
                localEngine.start();
                latch.await();
            } catch (InterruptedException e) {
                localEngine.pause();
                throw e;
            } finally {
                engine = null;
                try { sink.close(); } catch (Exception ignored) {}
            }
            if (wasPaused[0] || paused) throw new InterruptedException("paused");
            if (error[0] != null) throw new IOException(error[0]);
        }

        private File viaYtDlp(Video.Info info, Video.Choice choice,
                               YtDlp.Options opts, Map<String, Object> state,
                               File work, List<File> sidecars) throws Exception {
            opts.outputDir = work.getAbsolutePath();
            String[] moved = {null};
            Tools.Result r = runTool(Tools.ytdlpArgv(ctx,
                    YtDlp.downloadArgs(ytContext(), item.url, choice, opts)),
                    work, (line, err) -> {
                        YtDlp.Progress p = YtDlp.parseProgressLine(line);
                        if (p == null) return;
                        if (p.stage.equals("finished")) moved[0] = p.filename;
                        else if (p.total > 0) {
                            speed = (long) p.speed; conns = 8;
                            progress(p.downloaded, p.total);
                        } else if (p.percent >= 0) percent(p.percent);
                    });
            if (r.exitCode != 0)
                throw new IOException("yt-dlp failed: " + tail(r.stderrTail));
            File output = moved[0] != null ? new File(moved[0]) : null;
            if (output == null || !output.exists()) {
                // Fall back to the largest new media file in the work dir.
                File[] files = work.listFiles();
                if (files != null) for (File f : files) {
                    String n = f.getName().toLowerCase(Locale.ROOT);
                    if (f.isFile() && !n.endsWith(".part") && !n.equals("cookies.txt")
                            && (output == null || f.length() > output.length()))
                        output = f;
                }
            }
            if (output == null || !output.exists())
                throw new IOException("yt-dlp produced no file");
            File[] files = work.listFiles();
            if (files != null) for (File f : files) {
                String n = f.getName().toLowerCase(Locale.ROOT);
                if (f.isFile() && !f.equals(output)
                        && (n.endsWith(".srt") || n.endsWith(".vtt")
                                || n.endsWith(".ass") || n.endsWith(".jpg")))
                    sidecars.add(f);
            }
            return output;
        }

        private List<SponsorBlock.Segment> fetchSponsorSegments(
                String videoId, List<String> categories) throws IOException {
            String url = SponsorBlock.requestUrl(
                    SponsorBlock.DEFAULT_API, videoId, categories);
            Proto.HttpFetcher fetcher = manager.fetcherFor(item);
            try (Proto.FetchResult r = fetcher.open(url, null, -1, -1)) {
                if (r.code == 404) return new ArrayList<>();
                if (r.code >= 400) throw new IOException("SponsorBlock HTTP " + r.code);
                return SponsorBlock.parse(r.readText(), videoId);
            }
        }

        private void fetchToFile(String url, File dest) throws IOException {
            Proto.HttpFetcher fetcher = manager.fetcherFor(item);
            try (Proto.FetchResult r = fetcher.open(url, null, -1, -1)) {
                if (r.code >= 400) throw new IOException("HTTP " + r.code);
                try (OutputStream out = new BufferedOutputStream(
                        new FileOutputStream(dest))) {
                    Tools.copy(r.body, out);
                }
            }
        }
    }

    // ============================================================== media
    public static final class MediaRunner extends Base {
        public MediaRunner(Manager m, DownloadItem item,
                           List<RateLimiter> limiters, Proto.Events events) {
            super(m, item, limiters, events);
        }

        @Override protected void run() throws Exception {
            Map<String, Object> state = stateOf(item);
            String op = Json.str(state, "op", "convert");
            File work = Tools.workDir(ctx, item.id);
            events.onProbed(100, false);
            switch (op) {
                case "zip": doZip(state, work); break;
                case "extract": doExtract(state, work); break;
                default: doFfmpegOp(op, state, work); break;
            }
            Tools.deleteTree(work);
        }

        private void doFfmpegOp(String op, Map<String, Object> state, File work)
                throws Exception {
            Tools.ensure(ctx);
            String inputName = Json.str(state, "inputName", "input");
            File input = new File(work, "in-" + sanitizeFile(inputName));
            copyUriToFile(Uri.parse(item.url), input);
            Ffmpeg.MediaInfo info = probe(input, inputName);
            String outName = Json.str(state, "outputName", "");
            File output;
            switch (op) {
                case "convert": case "extractMp3": {
                    Ffmpeg.Target target = Ffmpeg.Target.valueOf(
                            Json.str(state, "target", "MP3"));
                    if (outName.isEmpty())
                        outName = stemOf(inputName) + "." + target.ext();
                    output = new File(work, outName);
                    runFfmpeg(Ffmpeg.convertArgs(info, target,
                            Json.bool(state, "high", false),
                            output.getAbsolutePath()),
                            work, info.duration, "convert");
                    break;
                }
                case "shrink": {
                    long targetBytes = Json.num(state, "targetBytes", 0);
                    Ffmpeg.ShrinkPlan plan = Ffmpeg.shrinkPlan(info, targetBytes);
                    if (!plan.possible)
                        throw new IOException("cannot make smaller: " + plan.verdict);
                    boolean audio = info.kind.equals("audio");
                    if (outName.isEmpty())
                        outName = stemOf(inputName) + " (smaller)."
                                + (audio ? "mp3" : "mp4");
                    output = new File(work, outName);
                    if (audio) {
                        runFfmpeg(Ffmpeg.shrinkArgs(info, plan, 2, "",
                                output.getAbsolutePath()),
                                work, info.duration, "make smaller");
                    } else {
                        File passOut = new File(work, "pass1.mp4");
                        String passlog = new File(work, "passlog").getAbsolutePath();
                        runFfmpeg(Ffmpeg.shrinkArgs(info, plan, 1, passlog,
                                passOut.getAbsolutePath()),
                                work, info.duration, "make smaller (pass 1)");
                        percent(50);
                        runFfmpeg(Ffmpeg.shrinkArgs(info, plan, 2, passlog,
                                output.getAbsolutePath()),
                                work, info.duration, "make smaller (pass 2)");
                    }
                    break;
                }
                case "trim": {
                    double start = Json.num(state, "trimStart", 0);
                    double end = Json.num(state, "trimEnd", -1);
                    if (outName.isEmpty())
                        outName = stemOf(inputName) + " (part)."
                                + Models.extensionOf(inputName);
                    output = new File(work, outName);
                    runFfmpeg(Ffmpeg.trimArgs(input.getAbsolutePath(), start, end,
                            output.getAbsolutePath()),
                            work, end > start ? end - start : info.duration, "trim");
                    break;
                }
                default: throw new IOException("unknown media op " + op);
            }
            checkPaused();
            if (!output.exists() || output.length() == 0)
                throw new IOException("no output produced");
            item.fileName = outName;
            item.targetUri = manager.publishFile(item, output, outName, "");
            item.totalSize = output.length();
            downloadedBytes = output.length();
            events.onCompleted(output.length());
        }

        private Ffmpeg.MediaInfo probe(File input, String inputName) {
            Ffmpeg.MediaInfo info = Ffmpeg.MediaInfo.byName(
                    input.getAbsolutePath(), input.length());
            info.ext = Models.extensionOf(inputName);
            try {
                Tools.Result r = runTool(Tools.ffprobeArgv(ctx,
                        Ffmpeg.probeArgs(input.getAbsolutePath())), null, null);
                if (r.exitCode == 0)
                    info = Ffmpeg.parseProbe(input.getAbsolutePath(),
                            input.length(), r.stdout);
            } catch (Exception ignored) {}
            return info;
        }

        private void doZip(Map<String, Object> state, File work) throws Exception {
            File staging = new File(work, "staging");
            staging.mkdirs();
            List<File> inputs = new ArrayList<>();
            for (Object o : Json.list(state, "inputs")) {
                Map<String, Object> m = Json.obj(o);
                if (m == null) continue;
                String uri = Json.str(m, "uri", "");
                String name = Json.str(m, "name", "file");
                boolean isTree = Json.bool(m, "tree", false);
                checkPaused();
                if (isTree) {
                    File dir = new File(staging, sanitizeFile(name));
                    copyTree(Uri.parse(uri), dir);
                    inputs.add(dir);
                } else {
                    File f = new File(staging, sanitizeFile(name));
                    copyUriToFile(Uri.parse(uri), f);
                    inputs.add(f);
                }
            }
            if (inputs.isEmpty()) throw new IOException("no files to pack");
            String outName = Json.str(state, "outputName", "archive.zip");
            File output = new File(work, outName);
            List<Archive.PackEntry> entries = Archive.packEntries(inputs);
            try (OutputStream out = new BufferedOutputStream(
                    new FileOutputStream(output))) {
                Archive.packZip(entries, out, new Archive.Progress() {
                    @Override public void onProgress(long done, long total, String e) {
                        if (total > 0) percent(done * 100.0 / total);
                    }
                    @Override public boolean cancelled() { return paused; }
                });
            }
            checkPaused();
            item.fileName = outName;
            item.targetUri = manager.publishFile(item, output, outName, "");
            item.totalSize = output.length();
            downloadedBytes = output.length();
            events.onCompleted(output.length());
        }

        private void doExtract(Map<String, Object> state, File work)
                throws Exception {
            String inputName = Json.str(state, "inputName", "archive.zip");
            Archive.Detected detected = Archive.detect(inputName);
            if (detected == null) throw new IOException("not an archive");
            if (!detected.supported())
                throw new IOException(detected.format
                        + " extraction is not supported on Android yet "
                        + "(zip, tar and tar.gz are)");
            File archive = new File(work, "in-" + sanitizeFile(inputName));
            copyUriToFile(Uri.parse(item.url), archive);
            File outDir = new File(work, "out");
            outDir.mkdirs();
            Archive.Progress progress = new Archive.Progress() {
                @Override public void onProgress(long done, long total, String e) {
                    percent(Math.min(95, done * 100.0
                            / Math.max(1, archive.length() * 4)));
                }
                @Override public boolean cancelled() { return paused; }
            };
            Archive.Result result;
            try (InputStream in = new BufferedInputStream(
                    new FileInputStream(archive))) {
                if (detected.format == Archive.Format.ZIP)
                    result = Archive.extractZip(in, archive.length(), outDir, progress);
                else
                    result = Archive.extractTar(in,
                            detected.format == Archive.Format.TAR_GZ,
                            archive.length(), outDir, progress);
            }
            checkPaused();
            if (result.files == 0) throw new IOException("archive was empty");
            // Publish into a folder named after the archive (upstream).
            String folder = detected.stem;
            long[] published = {0};
            String firstUri = manager.publishTree(item, outDir, folder, published);
            item.fileName = folder;
            item.targetUri = firstUri;
            item.totalSize = result.bytes;
            downloadedBytes = result.bytes;
            events.onCompleted(result.bytes);
        }

        private void copyUriToFile(Uri uri, File dest) throws IOException {
            if (dest.getParentFile() != null) dest.getParentFile().mkdirs();
            try (InputStream in = ctx.getContentResolver().openInputStream(uri);
                 OutputStream out = new BufferedOutputStream(
                         new FileOutputStream(dest))) {
                if (in == null) throw new IOException("cannot open " + uri);
                byte[] buf = new byte[64 * 1024];
                int n;
                while ((n = in.read(buf)) >= 0) {
                    if (n > 0) out.write(buf, 0, n);
                    if (paused) throw new InterruptedIOException("paused");
                }
            }
        }

        private void copyTree(Uri treeUri, File destDir) throws IOException {
            destDir.mkdirs();
            String treeDocId = DocumentsContract.getTreeDocumentId(treeUri);
            copyChildren(treeUri, treeDocId, destDir);
        }

        private void copyChildren(Uri treeUri, String docId, File destDir)
                throws IOException {
            Uri children = DocumentsContract.buildChildDocumentsUriUsingTree(
                    treeUri, docId);
            try (android.database.Cursor c = ctx.getContentResolver().query(
                    children, new String[]{
                            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                            DocumentsContract.Document.COLUMN_MIME_TYPE},
                    null, null, null)) {
                if (c == null) return;
                while (c.moveToNext()) {
                    String childId = c.getString(0);
                    String name = sanitizeFile(c.getString(1));
                    String mime = c.getString(2);
                    Uri docUri = DocumentsContract.buildDocumentUriUsingTree(
                            treeUri, childId);
                    if (DocumentsContract.Document.MIME_TYPE_DIR.equals(mime)) {
                        File sub = new File(destDir, name);
                        sub.mkdirs();
                        copyChildren(treeUri, childId, sub);
                    } else {
                        copyUriToFile(docUri, new File(destDir, name));
                    }
                }
            }
        }
    }

    // ---------------------------------------------------------------- misc
    static Sink fileSink(File file) throws IOException {
        final java.io.RandomAccessFile raf =
                new java.io.RandomAccessFile(file, "rw");
        return new Sink() {
            @Override public void writeAt(long off, byte[] b, int o, int l)
                    throws IOException {
                synchronized (raf) { raf.seek(off); raf.write(b, o, l); }
            }
            @Override public void setLength(long len) throws IOException {
                synchronized (raf) { raf.setLength(len); }
            }
            @Override public long length() throws IOException {
                synchronized (raf) { return raf.length(); }
            }
            @Override public void sync() throws IOException {
                synchronized (raf) { raf.getFD().sync(); }
            }
            @Override public void close() throws IOException { raf.close(); }
        };
    }

    static void copyFile(File from, File to) throws IOException {
        try (InputStream in = new BufferedInputStream(new FileInputStream(from));
             OutputStream out = new BufferedOutputStream(new FileOutputStream(to))) {
            Tools.copy(in, out);
        }
    }

    static String sanitizeFile(String name) {
        if (name == null || name.isEmpty()) return "file";
        StringBuilder b = new StringBuilder(name.length());
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            if (c < 0x20 || c == 0x7f || "\\/:*?\"<>|".indexOf(c) >= 0) b.append('_');
            else b.append(c);
        }
        String clean = b.toString().trim();
        if (clean.isEmpty() || clean.equals(".") || clean.equals("..")) return "file";
        return clean;
    }

    static String stemOf(String name) {
        int dot = name.lastIndexOf('.');
        return dot > 0 ? name.substring(0, dot) : name;
    }
}
