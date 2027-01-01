package com.sepehr.prism.service;

import android.content.*;
import android.net.Uri;
import com.sepehr.prism.data.*;
import com.sepehr.prism.data.Models.*;
import com.sepehr.prism.engine.*;
import com.sepehr.prism.proto.*;
import java.io.*;
import com.sepehr.prism.core.*;
import java.util.*;
import java.util.concurrent.*;

/**
 * Owns all download items and engines (upstream prism-core manager):
 * queue admission (global + per-queue concurrency), checkpoint persistence,
 * completion finalize (MediaStore IS_PENDING / SAF .prismpart rename).
 */
public final class Manager {
    public interface Observer {
        void onChanged();
        void onCompleted(DownloadItem item);
        void onFailed(DownloadItem item);
        /** Checksum verification finished (ok=false also notified). */
        default void onChecksum(DownloadItem item, boolean ok) {}
        /** Queue finished per its schedule onComplete=notify. */
        default void onQueueFinished(DownloadQueue queue) {}
    }

    private static Manager instance;
    public static synchronized Manager get(Context ctx) {
        if (instance == null) instance = new Manager(ctx.getApplicationContext());
        return instance;
    }

    private final Context ctx;
    private final Db db;
    private final Settings settings;
    private final Map<Long, Runner> engines = new ConcurrentHashMap<>();
    private final Map<Long, RateLimiter> queueLimiters = new ConcurrentHashMap<>();
    private final RateLimiter globalLimiter;
    private final List<Observer> observers = new CopyOnWriteArrayList<>();
    private final ExecutorService io = Executors.newCachedThreadPool();
    /** Pause/resume intent: async starts in flight + resumes tapped
     *  while the previous run was still winding down. */
    private final ResumeControl control = new ResumeControl();
    private boolean recovered;

    private Manager(Context ctx) {
        this.ctx = ctx;
        db = Db.get(ctx);
        settings = new Settings(ctx);
        globalLimiter = new RateLimiter(settings.speedLimiterEnabled() ? settings.speedLimit() : 0);
    }

    public void addObserver(Observer o) { observers.add(o); }
    public void removeObserver(Observer o) { observers.remove(o); }
    private void notifyChanged() { for (Observer o : observers) o.onChanged(); }

    public Db db() { return db; }
    public Context context() { return ctx; }
    public Settings settings() { return settings; }
    public boolean isRunning(long id) { Runner e = engines.get(id); return e != null && e.isRunning(); }
    public Runner engine(long id) { return engines.get(id); }
    public TorrentEngine torrentEngine(long id) {
        Runner r = engines.get(id);
        return r instanceof TorrentEngine ? (TorrentEngine) r : null;
    }
    public long totalSpeed() {
        long s = 0;
        for (Runner e : engines.values()) s += e.speedBps();
        return s;
    }
    public int activeCount() {
        int n = 0;
        for (Runner e : engines.values()) {
            if (!e.isRunning()) continue;
            // A seeding torrent does not occupy a queue slot.
            if (e instanceof TorrentEngine
                    && ((TorrentEngine) e).isSeeding()) continue;
            n++;
        }
        return n;
    }

    /** Any runner alive, including seeding torrents (foreground service). */
    public boolean anyRunning() {
        for (Runner e : engines.values()) if (e.isRunning()) return true;
        return false;
    }

    /**
     * Single source of truth for UI + notifications: DB rows merged with
     * live engine values. Progress callbacks only update the captured
     * item (the DB row is checkpointed periodically), so reading the DB
     * alone — as the notification used to — shows stale percent/bytes
     * and zero speed, out of sync with the app.
     */
    public List<DownloadItem> liveItems() {
        List<DownloadItem> items = db.downloads();
        for (DownloadItem d : items) {
            Runner e = engines.get(d.id);
            if (e != null && e.isRunning()) {
                d.downloaded = Math.max(d.downloaded, e.downloaded());
                d.speedBps = e.speedBps();
                d.activeConnections = e.activeConnections();
                if (d.status.equals("queued") || d.status.equals("paused"))
                    d.status = e.isPausing() ? "paused" : "downloading";
            } else {
                d.speedBps = 0;
            }
        }
        return items;
    }

    public boolean isPausing(long id) {
        Runner e = engines.get(id);
        return e != null && e.isRunning() && e.isPausing();
    }

    /** Called on app/service start: interrupted downloads become paused. */
    public synchronized void recover() {
        if (recovered) return;
        recovered = true;
        db.recoverInterrupted();
        if (settings.continueOnStart()) {
            db.runInTransaction(() -> {
                for (DownloadItem d : db.downloads())
                    if (d.status.equals("paused")) db.updateStatus(d.id, "queued");
            });
        }
        // Queued items (added with start-now, then the process died before
        // admission) must always re-enter admission on launch; previously
        // they sat forever unless continueOnStart was on.
        pump();
        notifyChanged();
    }

    public void refreshGlobalLimiter() {
        globalLimiter.setRate(settings.speedLimiterEnabled() ? settings.speedLimit() : 0);
    }

    // ------------------------------------------------------------------ add
    public DownloadItem add(String url, String fileName, String categoryId, long queueId,
                            int connections, String description, boolean startNow,
                            boolean openWhenFinished, String username, String password) {
        DownloadItem d = new DownloadItem();
        d.url = url; d.fileName = fileName; d.categoryId = categoryId; d.queueId = queueId;
        d.connections = Math.max(1, Math.min(settings.maxConnections(), connections));
        d.description = description == null ? "" : description;
        d.openWhenFinished = openWhenFinished;
        d.kind = Proto.kindOf(url);
        d.status = startNow ? "queued" : "paused";
        d.addedAt = System.currentTimeMillis();
        if (username != null && !username.isEmpty()) {
            d.username = username;
            d.passwordEnc = SecretBox.encrypt(password == null ? "" : password);
        }
        db.insert(d);
        notifyChanged();
        pump();
        return d;
    }

    /** Full Phase 2 add: caller fills every field on the item (mirrors,
     *  checksum, referer, headers, cookies, proxy, auth — password already
     *  SecretBox-encrypted by the dialog). */
    public DownloadItem addFull(DownloadItem d, boolean startNow) {
        if (d.kind == null || d.kind.equals("http"))
            d.kind = Proto.kindOf(d.url);
        d.connections = Math.max(1, Math.min(settings.maxConnections(), d.connections));
        if (d.description == null) d.description = "";
        d.status = startNow ? "queued" : "paused";
        d.addedAt = System.currentTimeMillis();
        db.insert(d);
        notifyChanged();
        pump();
        return d;
    }

    /** A file received via Prism Send joins the list as completed. */
    public void addReceived(DownloadItem d) {
        db.insert(d);
        notifyChanged();
    }

    /** Batch/grabber enqueue: classify per file when category is "auto". */
    public int addBatch(List<String> urls, String categoryId, long queueId,
                        int connections, boolean startNow, String referer,
                        long grabberProjectId) {
        List<Category> cats = db.categories();
        int[] n = {0};
        db.runInTransaction(() -> {
            for (String url : urls) {
                DownloadItem d = new DownloadItem();
                d.url = url;
                d.kind = Proto.kindOf(url);
                d.fileName = DownloadEngine.fileNameFrom(null, url);
                d.categoryId = categoryId == null || categoryId.equals("auto")
                        ? Models.classify(cats, d.fileName) : categoryId;
                d.queueId = queueId;
                d.connections = Math.max(1, Math.min(settings.maxConnections(), connections));
                d.referer = referer == null ? "" : referer;
                d.grabberProjectId = grabberProjectId;
                d.status = startNow ? "queued" : "paused";
                d.addedAt = System.currentTimeMillis();
                db.insert(d);
                n[0]++;
            }
        });
        notifyChanged();
        pump();
        return n[0];
    }

    // -------------------------------------------------------------- control
    public void resume(long id) {
        synchronized (this) {
            DownloadItem d = db.download(id);
            if (d == null) return;
            if ("send".equals(d.kind)) return; // received file, nothing to fetch
            Runner e = engines.get(id);
            boolean running = e != null && e.isRunning();
            ResumeControl.Resume decision = control.onResume(id, running,
                    running && e.isPausing());
            switch (decision) {
                case ALREADY_RUNNING:
                    return; // downloading already; nothing to resume
                case AFTER_PAUSE:
                    // Previous run still winding down. Remember the tap:
                    // its terminal callback re-queues instead of leaving
                    // the download paused (the reported device bug).
                    ensureQueueRunning(d.queueId);
                    return;
                case UNPAUSE_STARTING:
                    // Async start in flight; undo a pause recorded during
                    // "connecting" and let that same task run it — never
                    // admit a second engine for the same file.
                    ensureQueueRunning(d.queueId);
                    if (d.status.equals("paused") || d.status.equals("failed")) {
                        d.status = "connecting"; d.error = "";
                        db.update(d); notifyChanged();
                    }
                    return;
                default: // START
                    ensureQueueRunning(d.queueId);
                    d.status = "queued"; d.error = "";
                    db.update(d); notifyChanged(); pump();
            }
        }
    }

    public void pause(long id) {
        synchronized (this) {
            control.onPause(id); // explicit pause beats a remembered resume
            Runner e = engines.get(id);
            if (e != null && e.isRunning()) {
                e.pause();
                // Record the pause NOW, not only in the terminal
                // callback: if the runner is stuck winding down (blocked
                // read the close didn't wake, deadlocked worker), the row
                // used to stay "downloading" forever, the card showed
                // Paused with a Resume button whose tap only queued a
                // pendingResume that nothing ever consumed — stuck paused,
                // exactly as reported on device. UI + notification read
                // this row, so they agree immediately.
                DownloadItem d = db.download(id);
                if (d != null && !d.status.equals("trashed")
                        && !d.status.equals("completed")) {
                    d.status = "paused"; d.speedBps = 0; db.update(d);
                }
                notifyChanged();
                watchPausing(id, e);
            } else {
                // Queued, connecting (async start not yet an engine), or
                // a dead runner still in the map: record the pause in
                // the row; the start task honours it before launching.
                DownloadItem d = db.download(id);
                if (d != null && (d.status.equals("queued") || d.isActive())) {
                    d.status = "paused"; db.update(d); notifyChanged(); pump();
                }
            }
        }
    }

    /**
     * Watchdog for a runner that never finishes pausing. Normal pause
     * lands in well under a second (pause closes in-flight responses);
     * if the same runner is still alive+pausing after 4s it is stuck
     * (blocked socket read, native tool, protocol loop) and would strand
     * the download paused forever with Resume taps piling into
     * pendingResume. Force-detach it: the row goes paused (or straight
     * back to queued when Resume was tapped meanwhile) and admission
     * continues. The detached runner's late callbacks are ignored by
     * claimTerminal's identity check, and its paused flag stops any
     * further writes before they happen.
     */
    private void watchPausing(long id, Runner e) {
        io.execute(() -> {
            try { e.join(4000); } catch (InterruptedException ignored) {}
            synchronized (Manager.this) {
                if (engines.get(id) != e || !e.isRunning() || !e.isPausing())
                    return; // paused normally, or a newer run owns it
                engines.remove(id);
                try { e.cancel(); } catch (Exception ignored) {}
                DownloadItem d = db.download(id);
                if (d != null && !d.status.equals("trashed")
                        && !d.status.equals("completed")) {
                    d.status = control.consumePendingResume(id)
                            ? "queued" : "paused";
                    d.speedBps = 0;
                    db.update(d);
                } else {
                    control.clear(id);
                }
                notifyChanged(); pump();
            }
        });
    }

    /** True while an async start task is in flight (foreground service
     *  must not stop itself during "connecting"). */
    public boolean hasStarting() { return !control.startingIds().isEmpty(); }

    public void cancel(long id) { // upstream cancel = stop, keep partial for resume
        pause(id);
    }

    /** Explicit user resume must not be silently blocked by a stopped queue. */
    private void ensureQueueRunning(long queueId) {
        for (DownloadQueue q : db.queues())
            if (q.id == queueId && !q.running) { q.running = true; db.updateQueue(q); }
    }

    public void startAll() {
        db.runInTransaction(() -> {
            for (DownloadQueue q : db.queues())
                if (!q.running) { q.running = true; db.updateQueue(q); }
            for (DownloadItem d : db.downloads()) {
                if (d.status.equals("paused") || d.status.equals("failed")) {
                    db.updateStatus(d.id, "queued");
                } else {
                    rememberResumeIfPausing(d.id);
                }
            }
        });
        notifyChanged(); pump();
    }

    public void stopAll() {
        // Pause every active/queued download exactly like pause(id):
        // the row is recorded paused immediately and a stuck runner
        // gets the watchdog. The old version only paused engines and
        // queued rows, so active rows stayed "downloading" — after
        // Cancel all the notification reconcile treated them as a
        // fresh run, cleared the dismissal and resurrected them.
        java.util.Set<Long> ids = new java.util.LinkedHashSet<>(engines.keySet());
        for (DownloadItem d : db.downloads())
            if (d.isActive() || d.status.equals("queued")) ids.add(d.id);
        for (Long id : ids) pause(id);
        notifyChanged();
    }

    public void trash(long id) {
        Notify.cancelForDownload(ctx, id);
        control.clear(id);
        Runner e = engines.get(id);
        if (e != null) e.cancel();
        DownloadItem d = db.download(id);
        if (d != null) { d.status = "trashed"; db.update(d); notifyChanged(); pump(); }
    }

    public void restore(long id) {
        DownloadItem d = db.download(id);
        if (d != null) { d.status = d.totalSize > 0 && d.downloaded >= d.totalSize ? "completed" : "paused"; db.update(d); notifyChanged(); }
    }

    public void deleteForever(long id, boolean deleteFile) {
        Notify.cancelForDownload(ctx, id);
        control.clear(id);
        Runner e = engines.get(id);
        if (e != null) e.cancel();
        DownloadItem d = db.download(id);
        if (d != null && deleteFile) {
            Storage.delete(ctx, d.targetUri);
            if (d.extraUri != null && !d.extraUri.isEmpty())
                Storage.delete(ctx, d.extraUri);
            if ("torrent".equals(d.kind) && d.savePath != null
                    && !d.savePath.isEmpty())
                deleteRecursively(new java.io.File(d.savePath));
        }
        db.deleteDownload(id);
        notifyChanged(); pump();
    }

    static void deleteRecursively(java.io.File file) {
        if (file.isDirectory()) {
            java.io.File[] children = file.listFiles();
            if (children != null)
                for (java.io.File child : children) deleteRecursively(child);
        }
        file.delete();
    }

    public void setSpeedLimit(long id, long bps) {
        DownloadItem d = db.download(id);
        if (d != null) { d.speedLimit = bps; db.update(d); }
        Runner e = engines.get(id);
        if (e != null) e.setSpeedLimit(bps);
        notifyChanged();
    }

    // ------------------------------------------------- trash & history
    public int emptyTrash(boolean deleteFiles) {
        List<DownloadItem> targets = new ArrayList<>();
        for (DownloadItem d : db.downloads())
            if (d.status.equals("trashed")) targets.add(d);
        for (DownloadItem d : targets) {
            Notify.cancelForDownload(ctx, d.id);
            control.clear(d.id);
            Runner e = engines.get(d.id);
            if (e != null) e.cancel();
            if (deleteFiles) {
                Storage.delete(ctx, d.targetUri);
                if (d.extraUri != null && !d.extraUri.isEmpty())
                    Storage.delete(ctx, d.extraUri);
                if ("torrent".equals(d.kind) && d.savePath != null && !d.savePath.isEmpty())
                    deleteRecursively(new java.io.File(d.savePath));
            }
        }
        db.runInTransaction(() -> {
            for (DownloadItem d : targets) db.deleteDownload(d.id);
        });
        if (!targets.isEmpty()) { notifyChanged(); pump(); }
        return targets.size();
    }
    public int restoreAllTrash() {
        int[] n = {0};
        db.runInTransaction(() -> {
            for (DownloadItem d : db.downloads()) {
                if (!d.status.equals("trashed")) continue;
                String status = d.totalSize > 0 && d.downloaded >= d.totalSize
                        ? "completed" : "paused";
                db.updateStatus(d.id, status);
                n[0]++;
            }
        });
        if (n[0] > 0) notifyChanged();
        return n[0];
    }
    /** History clear (upstream: remove completed; extended options here):
     *  mode completed|failed|finished (completed+failed) -> trash;
     *  permanent=true deletes rows (and files when deleteFiles). */
    public int clearHistory(String mode, boolean permanent, boolean deleteFiles) {
        List<DownloadItem> targets = new ArrayList<>();
        for (DownloadItem d : db.downloads()) {
            boolean match = mode.equals("completed") ? d.isFinished()
                    : mode.equals("failed") ? d.status.equals("failed")
                    : d.isFinished() || d.status.equals("failed");
            if (match) targets.add(d);
        }
        for (DownloadItem d : targets) {
            Notify.cancelForDownload(ctx, d.id);
            control.clear(d.id);
            Runner e = engines.get(d.id);
            if (e != null) e.cancel();
            if (permanent && deleteFiles) {
                Storage.delete(ctx, d.targetUri);
                if (d.extraUri != null && !d.extraUri.isEmpty())
                    Storage.delete(ctx, d.extraUri);
                if ("torrent".equals(d.kind) && d.savePath != null && !d.savePath.isEmpty())
                    deleteRecursively(new java.io.File(d.savePath));
            }
        }
        db.runInTransaction(() -> {
            for (DownloadItem d : targets) {
                if (permanent) db.deleteDownload(d.id);
                else db.updateStatus(d.id, "trashed");
            }
        });
        if (!targets.isEmpty()) { notifyChanged(); pump(); }
        return targets.size();
    }

    // ------------------------------------------------------------ scheduler
    public void startQueue(long queueId, boolean retryFailed) {
        db.runInTransaction(() -> {
            for (DownloadQueue q : db.queues()) if (q.id == queueId) {
                q.running = true;
                db.updateQueue(q);
            }
            for (DownloadItem d : db.downloads()) {
                if (d.queueId != queueId) continue;
                if (retryFailed && d.status.equals("failed")) {
                    db.updateStatusAndError(d.id, "queued", "");
                } else if (d.status.equals("paused")
                        && !(d.totalSize > 0 && d.downloaded >= d.totalSize)) {
                    // Paused items in a scheduled queue start with it.
                    db.updateStatus(d.id, "queued");
                } else {
                    rememberResumeIfPausing(d.id);
                }
            }
        });
        notifyChanged();
        pump();
    }

    /** Start-all/queue-start while a run is winding down to paused:
     *  remember the intent so its terminal callback re-queues it. */
    private void rememberResumeIfPausing(long id) {
        Runner e = engines.get(id);
        if (e != null && e.isRunning() && e.isPausing())
            control.onResume(id, true, true);
    }

    public void stopQueue(long queueId) {
        // Pause engines first (outside the DB transaction: a runner's
        // terminal callback writes to the DB and must not queue behind
        // a transaction this thread is holding), then batch the rows.
        List<Long> pauseRows = new ArrayList<>();
        for (DownloadItem d : db.downloads()) {
            if (d.queueId != queueId) continue;
            control.onPause(d.id);
            Runner e = engines.get(d.id);
            if (e != null && e.isRunning()) e.pause();
            else if (d.status.equals("queued") || d.isActive())
                pauseRows.add(d.id);
        }
        db.runInTransaction(() -> {
            for (DownloadQueue q : db.queues()) if (q.id == queueId) {
                q.running = false;
                db.updateQueue(q);
            }
            for (Long id : pauseRows) db.updateStatus(id, "paused");
        });
        notifyChanged();
    }

    /** After a completion: schedule onComplete actions when a queue drains. */
    private void checkQueueDrained(long queueId) {
        DownloadQueue queue = null;
        for (DownloadQueue q : db.queues()) if (q.id == queueId) queue = q;
        if (queue == null || !queue.schedule.enabled) return;
        if ("none".equals(queue.schedule.onComplete)) return;
        for (DownloadItem d : db.downloads())
            if (d.queueId == queueId && (d.isActive() || d.status.equals("queued")))
                return;
        if ("notify".equals(queue.schedule.onComplete)) {
            for (Observer o : observers) o.onQueueFinished(queue);
        } else if ("stopQueue".equals(queue.schedule.onComplete)) {
            queue.running = false;
            db.updateQueue(queue);
            notifyChanged();
        }
    }

    // -------------------------------------------------------------- checksum
    public interface ChecksumCallback { void done(boolean ok, String detail); }

    /** Streaming verify of the finished file against its expected checksum. */
    public void verifyChecksum(long id, ChecksumCallback cb) {
        io.execute(() -> {
            DownloadItem d = db.download(id);
            boolean ok = false;
            String detail = "";
            try {
                if (d == null) throw new IOException("not found");
                Checksum.Expected expected = Checksum.parse(d.checksum);
                if (expected == null) throw new IOException("no checksum set");
                if (d.targetUri == null) throw new IOException("no file");
                try (InputStream in = ctx.getContentResolver()
                        .openInputStream(Uri.parse(d.targetUri))) {
                    if (in == null) throw new IOException("cannot open file");
                    String actual = Checksum.hashHex(expected.algo, in);
                    ok = actual.equals(expected.hex);
                    detail = expected.algo + ": " + actual;
                }
                d.checksumStatus = ok ? "ok" : "mismatch";
            } catch (Exception e) {
                if (d != null) d.checksumStatus = "error";
                detail = String.valueOf(e.getMessage());
            }
            if (d != null) {
                db.updateChecksumStatus(d.id, d.checksumStatus);
                for (Observer o : observers) o.onChecksum(d, ok);
                notifyChanged();
            }
            if (cb != null) cb.done(ok, detail);
        });
    }

    // ------------------------------------------------------------ change URL
    public interface ChangeUrlCallback { void done(boolean ok, String detail); }

    /** Upstream "Refresh download address": probe the new URL, require the
     *  same size (and ETag when both known) as the partial download, then
     *  switch and resume if it was running. */
    public void changeUrl(long id, String newUrl, ChangeUrlCallback cb) {
        io.execute(() -> {
            DownloadItem d = db.download(id);
            if (d == null) { if (cb != null) cb.done(false, "not found"); return; }
            boolean wasRunning = isRunning(id) || d.isActive()
                    || d.status.equals("queued");
            try {
                DownloadEngine.Request probeReq = buildRequest(d, null);
                probeReq.url = newUrl;
                DownloadEngine.ProbeInfo p =
                        new DownloadEngine(probeReq, null, null).probeOnly();
                if (d.totalSize > 0 && p.totalSize > 0 && p.totalSize != d.totalSize)
                    throw new IOException("size differs: " + p.totalSize
                            + " vs " + d.totalSize);
                if (emptyToNull(d.etag) != null && p.etag != null
                        && !d.etag.equals(p.etag) && d.downloaded > 0)
                    throw new IOException("file changed on server (ETag differs)");
                Runner e = engines.get(id);
                if (e != null) {
                    control.clear(id);
                    e.pause();
                    e.join(5000);
                    // Still winding down: its terminal callback must
                    // re-queue with the new URL, not strand it paused.
                    if (e.isRunning() && wasRunning)
                        control.onResume(id, true, true);
                }
                DownloadItem fresh = db.download(id);
                if (fresh == null) throw new IOException("not found");
                fresh.url = newUrl;
                fresh.finalUrl = p.finalUrl;
                fresh.etag = p.etag;
                fresh.lastModified = p.lastModified;
                fresh.resumable = p.resumable;
                if (p.totalSize > 0) fresh.totalSize = p.totalSize;
                fresh.error = "";
                fresh.status = wasRunning ? "queued" : "paused";
                db.update(fresh);
                notifyChanged();
                pump();
                if (cb != null) cb.done(true, "");
            } catch (Exception ex) {
                if (cb != null) cb.done(false, String.valueOf(ex.getMessage()));
            }
        });
    }

    // ------------------------------------------------------- export / import
    /** Settings JSON export. Passwords are excluded (documented). */
    /** Settings that never leave the device (passwords, HF token, Send PIN). */
    static boolean isSecretSetting(String key) {
        String k = key.toLowerCase(java.util.Locale.ROOT);
        return k.startsWith("auth.") || k.contains("password")
                || k.contains("token") || k.contains("pinenc")
                || k.equals("send.history") || k.equals("send.favourites");
    }

    public String exportSettingsJson() {
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("app", "prism");
        root.put("kind", "settings");
        root.put("version", 1);
        Map<String, Object> map = new LinkedHashMap<>();
        for (Map.Entry<String, String> e : db.allSettings().entrySet()) {
            if (isSecretSetting(e.getKey())) continue;
            map.put(e.getKey(), e.getValue());
        }
        root.put("settings", map);
        return Json.write(root);
    }

    /** Validates and applies a settings export; returns applied count. */
    public int importSettingsJson(String text) {
        Map<String, Object> root = Json.parseObject(text);
        Map<String, Object> parsed = Json.obj(root.get("settings"));
        // tolerate a bare settings object
        final Map<String, Object> map = parsed != null ? parsed : root;
        int[] n = {0};
        db.runInTransaction(() -> {
            for (Map.Entry<String, Object> e : map.entrySet()) {
                String key = e.getKey();
                if (!key.matches("[A-Za-z0-9_.-]+")) continue;
                if (isSecretSetting(key)) continue;
                Object v = e.getValue();
                if (v instanceof String || v instanceof Number || v instanceof Boolean) {
                    db.putSetting(key, String.valueOf(v));
                    n[0]++;
                }
            }
        });
        if (n[0] == 0) throw new IllegalArgumentException("no settings found");
        refreshGlobalLimiter();
        notifyChanged();
        return n[0];
    }

    /** Download list export, upstream export_list shape
     *  {app:"prism", version:1, items:[{url,fileName,saveDir,category,
     *  description,referer,status,size,checksum,kind}]} + Phase 2 extras. */
    public String exportListJson() {
        List<Object> items = new ArrayList<>();
        List<DownloadItem> all = db.downloads();
        Collections.reverse(all); // upstream sorts by added_at ascending
        for (DownloadItem d : all) {
            if (d.status.equals("trashed")) continue;
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("url", d.url);
            m.put("fileName", d.fileName);
            m.put("saveDir", d.savePath);
            m.put("category", d.categoryId);
            m.put("description", d.description);
            m.put("referer", d.referer);
            m.put("status", d.status);
            m.put("size", d.totalSize);
            m.put("checksum", d.checksum);
            m.put("kind", d.kind);
            m.put("mirrors", d.mirrorList());
            m.put("queueId", d.queueId);
            m.put("connections", d.connections);
            items.add(m);
        }
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("app", "prism");
        root.put("version", 1);
        root.put("items", items);
        return Json.write(root);
    }

    /** Imports an exported list (items come back paused) or, like upstream,
     *  a plain-text file of URLs. Returns imported count. */
    public int importList(String text) {
        String trimmed = text == null ? "" : text.trim();
        if (!trimmed.startsWith("{")) {
            List<String> urls = new ArrayList<>();
            for (com.sepehr.prism.core.AllLinks.Entry e
                    : com.sepehr.prism.core.AllLinks.analyze(trimmed).entries)
                urls.add(e.url);
            if (urls.isEmpty()) throw new IllegalArgumentException("no links in this file");
            long queueId = db.queues().isEmpty() ? 0 : db.queues().get(0).id;
            return addBatch(urls, "auto", queueId, settings.defaultConnections(),
                    false, "", 0);
        }
        Map<String, Object> root = Json.parseObject(trimmed);
        List<DownloadQueue> queues = db.queues();
        Set<Long> queueIds = new HashSet<>();
        for (DownloadQueue q : queues) queueIds.add(q.id);
        long fallbackQueueId = queues.isEmpty() ? 0 : queues.get(0).id;
        int[] n = {0};
        db.runInTransaction(() -> {
            for (Object o : Json.list(root, "items")) {
                Map<String, Object> m = Json.obj(o);
                if (m == null) continue;
                String url = Json.str(m, "url", "");
                if (!url.startsWith("http") && !url.startsWith("ftp")
                        && !url.startsWith("magnet:")) continue;
                DownloadItem d = new DownloadItem();
                d.url = url;
                d.kind = Proto.kindOf(url); // never trust imported kind
                d.fileName = Json.str(m, "fileName", "");
                if (d.fileName.isEmpty()) d.fileName = DownloadEngine.fileNameFrom(null, url);
                d.categoryId = Json.str(m, "category", "other");
                d.description = Json.str(m, "description", "");
                d.referer = Json.str(m, "referer", "");
                d.checksum = Json.str(m, "checksum", "");
                d.totalSize = Math.max(-1, Json.num(m, "size", -1));
                d.queueId = Json.num(m, "queueId", 0);
                if (!queueIds.contains(d.queueId)) d.queueId = fallbackQueueId;
                d.connections = Math.max(1, Math.min(settings.maxConnections(),
                        (int) Json.num(m, "connections", settings.defaultConnections())));
                StringBuilder mirrors = new StringBuilder();
                for (Object mm : Json.list(m, "mirrors")) {
                    if (mirrors.length() > 0) mirrors.append('\n');
                    mirrors.append(String.valueOf(mm));
                }
                d.mirrors = mirrors.toString();
                d.status = "paused";
                d.addedAt = System.currentTimeMillis();
                db.insert(d);
                n[0]++;
            }
        });
        if (n[0] == 0) throw new IllegalArgumentException("no downloads in this file");
        notifyChanged();
        return n[0];
    }

    // ------------------------------------------------------------- admission
    /** Starts queued downloads respecting global + queue concurrency and queue running flag. */
    public synchronized void pump() {
        List<DownloadQueue> queues = db.queues();
        Map<Long, DownloadQueue> byId = new HashMap<>();
        for (DownloadQueue q : queues) byId.put(q.id, q);
        int globalMax = settings.maxSimultaneous();
        // One pass for running counts (Phase 5: no per-item rescans), then
        // admit queued items oldest-first so queue order is the add order
        // (HF small files before weights, batch order, …).
        List<DownloadItem> all = db.downloads();
        Map<Long, Integer> runningInQueue = new HashMap<>();
        boolean mediaBusy = false;
        int active = 0;
        for (DownloadItem d : all) {
            // An async start in flight occupies its slot already:
            // counting only live engines over-admitted past
            // maxSimultaneous whenever pump ran twice during
            // "connecting".
            boolean starting = control.isStarting(d.id);
            if (!starting && !isRunning(d.id)) continue;
            Runner e = engines.get(d.id);
            if (!starting && e instanceof TorrentEngine
                    && ((TorrentEngine) e).isSeeding()) continue;
            active++;
            Integer n = runningInQueue.get(d.queueId);
            runningInQueue.put(d.queueId, n == null ? 1 : n + 1);
            if ("media".equals(d.kind)) mediaBusy = true;
        }
        List<DownloadItem> queued = new ArrayList<>();
        for (DownloadItem d : all)
            if (d.status.equals("queued") && !isRunning(d.id)
                    && !control.isStarting(d.id)) queued.add(d);
        Collections.sort(queued, new Comparator<DownloadItem>() {
            @Override public int compare(DownloadItem a, DownloadItem b) {
                int c = Long.compare(a.addedAt, b.addedAt);
                return c != 0 ? c : Long.compare(a.id, b.id);
            }
        });
        for (DownloadItem d : queued) {
            if (globalMax > 0 && active >= globalMax) break;
            DownloadQueue q = byId.get(d.queueId);
            if (q != null) {
                if (!q.running) continue;
                Integer n = runningInQueue.get(q.id);
                if (q.maxConcurrent > 0 && n != null && n >= q.maxConcurrent)
                    continue;
            }
            // Media/archive tool jobs run one at a time (upstream Tools).
            if ("media".equals(d.kind) && mediaBusy) continue;
            startEngine(d, q);
            active++;
            Integer n = runningInQueue.get(d.queueId);
            runningInQueue.put(d.queueId, n == null ? 1 : n + 1);
            if ("media".equals(d.kind)) mediaBusy = true;
        }
        if (active > 0) DownloadService.start(ctx);
        notifyChanged();
    }

    private RateLimiter queueLimiter(DownloadQueue q) {
        if (q == null) return new RateLimiter(0);
        RateLimiter l = queueLimiters.computeIfAbsent(q.id, k -> new RateLimiter(q.speedLimit));
        l.setRate(q.speedLimit);
        return l;
    }

    /** Engine request for an item: per-download proxy/auth/headers win over
     *  global settings. Also installs the global Authenticator used for
     *  HTTPS-proxy CONNECT and SOCKS5 username/password (HttpURLConnection
     *  consults java.net.Authenticator for both). */
    public DownloadEngine.Request buildRequest(DownloadItem item, DownloadQueue queue) {
        DownloadEngine.Request req = new DownloadEngine.Request();
        req.url = item.url;
        req.connections = item.connections;
        req.maxRetries = settings.maxRetries();
        req.speedLimit = item.speedLimit;
        req.extraLimiters = Arrays.asList(queueLimiter(queue), globalLimiter);
        req.mirrors = item.mirrorList();
        req.referer = item.referer.isEmpty() ? null : item.referer;
        req.cookies = item.cookies.isEmpty() ? null : item.cookies;
        req.headers = parseHeaders(item.headers);
        String ua = !item.userAgent.isEmpty() ? item.userAgent : settings.userAgent();
        if (!ua.isEmpty()) req.userAgent = ua;
        // Auth: Phase 2 columns, with Phase 1 auth.<id> setting as fallback
        // (migrated to encrypted columns on first use).
        req.username = item.username;
        req.password = SecretBox.decrypt(item.passwordEnc);
        req.authMode = item.authMode;
        req.domain = item.domain;
        if (req.username.isEmpty()) {
            String auth = db.setting("auth." + item.id, "");
            if (!auth.isEmpty()) {
                String[] parts = auth.split("\n", 2);
                req.username = parts[0];
                req.password = parts.length > 1 ? parts[1] : "";
                item.username = req.username;
                item.passwordEnc = SecretBox.encrypt(req.password);
                db.update(item);
                db.deleteSetting("auth." + item.id);
            }
        }
        req.proxy = resolveProxy(item);
        installProxyAuthenticator(req.proxy);
        // Hugging Face token (Phase 5, upstream authorize()): added only
        // now, only for a /resolve/ link on the configured server, never
        // stored with the download; the engine strips it on the redirect
        // to the download CDN.
        boolean hasAuth = false;
        for (String k : req.headers.keySet())
            if (k.equalsIgnoreCase("authorization")) hasAuth = true;
        if (!hasAuth && HuggingFace.shouldAuthorize(item.url, settings.hfEndpoint())) {
            String token = HuggingFace.cleanToken(
                    SecretBox.decrypt(settings.hfTokenEnc()));
            if (token != null)
                req.headers.put("Authorization", "Bearer " + token);
        }
        return req;
    }

    /** Global proxy for a one-off API call (Hugging Face search/repo). */
    public ProxySpec proxyForUrl(String url) {
        ProxySpec spec = resolveProxy(null);
        installProxyAuthenticator(spec);
        return spec;
    }

    // ------------------------------------------------- Phase 5 Hugging Face
    /** The "Hugging Face" queue: two files at a time (upstream). */
    public synchronized DownloadQueue ensureHfQueue() {
        for (DownloadQueue q : db.queues())
            if (HuggingFace.QUEUE_NAME.equals(q.name)) return q;
        DownloadQueue q = new DownloadQueue();
        q.name = HuggingFace.QUEUE_NAME;
        q.maxConcurrent = 2;
        q.speedLimit = 0;
        q.position = db.queues().size();
        q.running = true;
        q.id = db.insertQueue(q);
        notifyChanged();
        return q;
    }

    /**
     * Add chosen model files (upstream hf_add): small files first, each an
     * ordinary multi-connection download with its SHA-256, into the model
     * folder (saveSubdir under Download/Prism, or under treeUri when a
     * models folder was picked), category Other, description
     * "owner/name · Hugging Face", overwrite inside the model's folder.
     * mode: "queue" (HF queue, started), "now" (main queue), "later".
     * Returns how many were added.
     */
    public int addModelFiles(HuggingFace.Repo repo,
                             List<HuggingFace.RepoFile> chosen,
                             String saveSubdir, String treeUri,
                             String treeLabel, String mode) {
        List<HuggingFace.RepoFile> files = new ArrayList<>(chosen);
        HuggingFace.downloadOrder(files);
        String server = HuggingFace.endpoint(settings.hfEndpoint());
        long queueId = 0;
        boolean startNow = true;
        if ("queue".equals(mode)) {
            DownloadQueue q = ensureHfQueue();
            q.running = true;
            db.updateQueue(q);
            queueId = q.id;
        } else if ("later".equals(mode)) {
            startNow = false;
            List<DownloadQueue> qs = db.queues();
            queueId = qs.isEmpty() ? 0 : qs.get(0).id;
        } else {
            List<DownloadQueue> qs = db.queues();
            queueId = qs.isEmpty() ? 0 : qs.get(0).id;
        }
        int added = 0;
        long now = System.currentTimeMillis();
        for (HuggingFace.RepoFile f : files) {
            String rel = HuggingFace.localRelative(f.path);
            if (rel == null) continue;
            int slash = rel.lastIndexOf('/');
            String dir = slash > 0 ? rel.substring(0, slash) : "";
            String name = slash > 0 ? rel.substring(slash + 1) : rel;
            DownloadItem d = new DownloadItem();
            d.url = HuggingFace.fileUrl(server, repo.kind, repo.id,
                    repo.sha, f.path);
            d.fileName = name;
            d.categoryId = "other";
            d.queueId = queueId;
            d.connections = settings.defaultConnections();
            d.description = repo.id + " · Hugging Face";
            d.totalSize = f.size > 0 ? f.size : -1;
            d.checksum = f.sha256 == null ? "" : "sha256:" + f.sha256;
            d.conflictMode = "overwrite";
            d.saveSubdir = dir.isEmpty() ? saveSubdir
                    : saveSubdir + "/" + dir;
            Map<String, Object> state = new LinkedHashMap<>();
            state.put("hf", 1);
            state.put("repo", repo.id);
            if (treeUri != null && !treeUri.isEmpty()) {
                state.put("treeUri", treeUri);
                state.put("treeLabel", treeLabel == null ? "" : treeLabel);
            }
            d.protoState = Json.write(state);
            d.kind = "http";
            d.status = startNow ? "queued" : "paused";
            d.addedAt = now + added; // keep small-first admission order
            db.insert(d);
            added++;
        }
        notifyChanged();
        pump();
        return added;
    }

    /** Tree URI snapshot stored on an item (HF/Send custom folder), or "". */
    static String itemTreeUri(DownloadItem item) {
        try {
            Map<String, Object> state = Json.parseObject(
                    item.protoState == null ? "" : item.protoState);
            return Json.str(state, "treeUri", "");
        } catch (Exception e) { return ""; }
    }
    static String itemTreeLabel(DownloadItem item) {
        try {
            Map<String, Object> state = Json.parseObject(
                    item.protoState == null ? "" : item.protoState);
            return Json.str(state, "treeLabel", "");
        } catch (Exception e) { return ""; }
    }

    public static Map<String, String> parseHeaders(String text) {
        Map<String, String> out = new LinkedHashMap<>();
        if (text != null) for (String line : text.split("\n")) {
            int colon = line.indexOf(':');
            if (colon > 0) {
                String k = line.substring(0, colon).trim();
                String v = line.substring(colon + 1).trim();
                if (!k.isEmpty()) out.put(k, v);
            }
        }
        return out;
    }

    private ProxySpec resolveProxy(DownloadItem item) {
        ProxySpec spec = new ProxySpec();
        if (item != null && !item.proxyMode.isEmpty()) {
            spec.mode = item.proxyMode;
            spec.host = item.proxyHost;
            spec.port = item.proxyPort;
            spec.username = item.proxyUsername;
            spec.password = SecretBox.decrypt(item.proxyPasswordEnc);
        } else {
            spec.mode = settings.proxyMode();
            spec.host = settings.proxyHost();
            spec.port = settings.proxyPort();
            spec.username = settings.proxyUsername();
            spec.password = SecretBox.decrypt(settings.proxyPasswordEnc());
            spec.bypass = ProxySpec.parseList(settings.proxyBypass());
            spec.onlyListed = settings.proxyOnlyListed();
            spec.onlyFor = ProxySpec.parseList(settings.proxyOnlyFor());
        }
        return spec;
    }

    // Proxy credentials keyed by proxy host:port: a per-download proxy
    // must not overwrite the global one's credentials (or vice versa),
    // and credentials are only handed to the proxy they belong to.
    private static final Map<String, ProxySpec> PROXY_CREDS = new ConcurrentHashMap<>();
    private static volatile ProxySpec lastAuthenticatorProxy;
    private static volatile boolean authenticatorInstalled;
    private static void installProxyAuthenticator(ProxySpec spec) {
        if (spec != null && spec.host != null && !spec.host.isEmpty()
                && spec.username != null && !spec.username.isEmpty()) {
            PROXY_CREDS.put(spec.host.toLowerCase(Locale.ROOT) + ":" + spec.port, spec);
            lastAuthenticatorProxy = spec;
        }
        if (authenticatorInstalled) return;
        synchronized (Manager.class) {
            if (authenticatorInstalled) return;
            authenticatorInstalled = true;
            java.net.Authenticator.setDefault(new java.net.Authenticator() {
                @Override protected java.net.PasswordAuthentication getPasswordAuthentication() {
                    if (getRequestorType() != RequestorType.PROXY) return null;
                    String host = getRequestingHost();
                    ProxySpec p = host != null
                            ? PROXY_CREDS.get(host.toLowerCase(Locale.ROOT)
                                    + ":" + getRequestingPort())
                            : lastAuthenticatorProxy;
                    if (p != null && p.username != null && !p.username.isEmpty()) {
                        return new java.net.PasswordAuthentication(
                                p.username, (p.password == null ? "" : p.password).toCharArray());
                    }
                    return null;
                }
            });
        }
    }


    // ------------------------------------------------------- Phase 3 proto
    /** HTTP fetcher with the item's proxy/auth/headers (HLS/DASH/trackers). */
    public Proto.HttpFetcher fetcherFor(DownloadItem item) {
        Proto.HttpFetcher fetcher = new Proto.HttpFetcher();
        DownloadEngine.Request req = buildRequest(item, null);
        fetcher.proxy = req.proxy;
        fetcher.username = req.username;
        fetcher.password = req.password;
        fetcher.referer = req.referer;
        fetcher.cookies = req.cookies;
        fetcher.headers = req.headers;
        fetcher.userAgent = req.userAgent;
        return fetcher;
    }

    /**
     * Apply a runner failure to its row. A late error must not fail a
     * download the user already paused (pause is recorded in the row
     * immediately, v1.2.1), nor a trashed/completed one; but a Resume
     * tapped while the run was winding down (pendingResume) wins over
     * both paused and failed — the download goes straight back to
     * queued. Returns true only when the row actually became "failed"
     * (the only case observers/notifications should hear about).
     * Callers hold synchronized(this).
     */
    private boolean applyFailure(DownloadItem row, String error) {
        if (row.status.equals("trashed") || row.isFinished()) {
            control.clear(row.id);
            return false;
        }
        if (control.consumePendingResume(row.id)) {
            row.status = "queued";
            row.error = "";
        } else if (row.status.equals("paused")) {
            // Stay paused; do not record the late error on the row.
        } else {
            row.status = "failed";
            row.error = error;
        }
        row.speedBps = 0;
        return row.status.equals("failed");
    }

    private Proto.Events protoEvents(final DownloadItem item,
                                     final Runner[] self) {
        return new Proto.Events() {
            @Override public void onProbed(long total, boolean resumable) {
                synchronized (Manager.this) {
                    if (!isCurrentRunner(item, self[0])) return;
                    DownloadItem row = freshRow(item);
                    if (total > 0) row.totalSize = total;
                    row.resumable = resumable;
                    if (!row.isFinished()
                            && !row.status.equals("trashed")
                            && !row.status.equals("paused"))
                        row.status = "downloading";
                    db.update(row);
                    syncCaptured(item, row);
                    item.resumable = row.resumable;
                }
                notifyChanged();
            }
            @Override public void onProgress(long done, long total, long speed,
                                             int conns, long uploaded) {
                item.downloaded = done;
                if (total > 0) item.totalSize = total;
                item.speedBps = speed;
                item.activeConnections = conns;
                item.uploaded = uploaded;
                notifyChanged();
            }
            @Override public void onCheckpoint(String state) {
                synchronized (Manager.this) {
                    if (!isCurrentRunner(item, self[0])) return;
                    DownloadItem row = freshRow(item);
                    row.protoState = mergeState(row.protoState, state);
                    row.downloaded = Math.max(row.downloaded, item.downloaded);
                    if (item.totalSize > 0) row.totalSize = item.totalSize;
                    row.uploaded = item.uploaded;
                    db.updateProtoCheckpoint(row.id, row.protoState,
                            row.downloaded, row.totalSize);
                    if (row.uploaded > 0) db.updateUploaded(row.id, row.uploaded);
                    item.protoState = row.protoState;
                    item.status = row.status;
                }
            }
            @Override public void onCompleted(long total) {
                synchronized (Manager.this) {
                    if (!isCurrentRunner(item, self[0])) return;
                    DownloadItem row = freshRow(item);
                    if (row.status.equals("trashed")) {
                        control.clear(item.id);
                        return;
                    }
                    control.clear(item.id);
                    // Phase 4 mux hook: HLS/DASH separate audio (and
                    // optional remux-to-MP4) go through bundled ffmpeg
                    // before finishing.
                    if (("hls".equals(item.kind) || "dash".equals(item.kind))
                            && needsMux(row)) {
                        syncCaptured(item, row);
                        io.execute(() -> muxStreamOutput(item, total));
                        return;
                    }
                    completeProto(row, total);
                }
            }
            private void completeProto(DownloadItem row, long total) {
                if (total > 0) row.totalSize = total;
                row.downloaded = row.totalSize > 0 ? row.totalSize : Math.max(0, total);
                row.status = "completed";
                row.finishedAt = System.currentTimeMillis();
                row.speedBps = 0; row.error = "";
                if (!"torrent".equals(row.kind)) finalizeTarget(row);
                // Drop an unused separate-audio file (muxed stream).
                if (row.extraUri != null && !row.extraUri.isEmpty()
                        && Storage.length(ctx, row.extraUri) == 0) {
                    Storage.delete(ctx, row.extraUri);
                    row.extraUri = "";
                }
                db.update(row);
                syncCaptured(item, row);
                item.extraUri = row.extraUri;
                for (Observer o : observers) o.onCompleted(item);
                notifyChanged(); pump();
                checkQueueDrained(row.queueId);
            }
            @Override public void onPaused(String state) {
                synchronized (Manager.this) {
                    if (!isCurrentRunner(item, self[0])) return;
                    DownloadItem row = freshRow(item);
                    row.protoState = mergeState(row.protoState, state);
                    if (!row.status.equals("trashed") && !row.isFinished()) {
                        // Resume tapped while winding down re-queues
                        // here; onStopped's pump admits it once this
                        // runner is out of the map.
                        row.status = control.consumePendingResume(item.id)
                                ? "queued" : "paused";
                    } else {
                        control.clear(item.id);
                    }
                    row.speedBps = 0;
                    db.update(row);
                    syncCaptured(item, row);
                    item.protoState = row.protoState;
                    notifyChanged(); pump();
                }
            }
            @Override public void onFailed(String error) {
                synchronized (Manager.this) {
                    if (!isCurrentRunner(item, self[0])) return;
                    DownloadItem row = freshRow(item);
                    boolean failed = applyFailure(row, error);
                    db.update(row);
                    syncCaptured(item, row);
                    if (failed)
                        for (Observer o : observers) o.onFailed(item);
                    notifyChanged(); pump();
                }
            }
            @Override public void onStopped() {
                synchronized (Manager.this) {
                    if (!claimTerminal(item, self[0])) return;
                    DownloadItem row = freshRow(item);
                    if (row.isActive()) {
                        row.status = control.consumePendingResume(item.id)
                                ? "queued" : "paused";
                    }
                    row.speedBps = 0;
                    row.activeConnections = 0;
                    db.update(row);
                    syncCaptured(item, row);
                    notifyChanged(); pump();
                }
            }
        };
    }

    static String mergeState(String oldState, String newState) {
        Map<String, String> merged = Proto.decodeState(oldState);
        merged.putAll(Proto.decodeState(newState));
        return Proto.encodeState(merged);
    }

    private void startProto(DownloadItem item, DownloadQueue queue)
            throws IOException {
        Map<String, String> state = Proto.decodeState(item.protoState);
        List<RateLimiter> limiters = Arrays.asList(queueLimiter(queue),
                globalLimiter);
        Runner runner;
        final Runner[] self = new Runner[1];
        Sink sink = null, audioSink = null;
        try {
            if ("torrent".equals(item.kind)) {
                runner = buildTorrentEngine(item, limiters, false, self);
            } else {
                if (item.targetUri == null || item.targetUri.isEmpty()
                        || !Storage.exists(ctx, item.targetUri)) {
                    createTarget(item);
                    if (item.targetUri == null) throw new IOException("Cannot create file");
                    db.update(item);
                }
                sink = Storage.openSink(ctx, Uri.parse(item.targetUri));
                if ("hls".equals(item.kind) || "dash".equals(item.kind)) {
                    if (!"0".equals(state.getOrDefault("audioSeparate", ""))) {
                        if (item.extraUri == null || item.extraUri.isEmpty()
                                || !Storage.exists(ctx, item.extraUri)) {
                            createExtraTarget(item);
                            db.update(item);
                        }
                        if (item.extraUri != null && !item.extraUri.isEmpty())
                            audioSink = Storage.openSink(ctx, Uri.parse(item.extraUri));
                    }
                    boolean audioOnly = "1".equals(state.getOrDefault("audioOnly", ""))
                            || settings.audioOnlyDefault();
                    if ("hls".equals(item.kind)) {
                        runner = new Hls.Runner(item.url, fetcherFor(item), sink,
                                audioSink, item.connections, item.speedLimit,
                                limiters, settings.preferredHeight(),
                                Proto.stateInt(state, "variantIndex", -1),
                                audioOnly, item.protoState, protoEvents(item, self));
                    } else {
                        runner = new Dash.Runner(item.url, fetcherFor(item), sink,
                                audioSink, item.connections, item.speedLimit,
                                limiters, settings.preferredHeight(),
                                state.getOrDefault("videoRepId", ""),
                                state.getOrDefault("audioRepId", ""),
                                audioOnly, item.protoState, protoEvents(item, self));
                    }
                } else if ("ftp".equals(item.kind)) {
                    Ftp.SocketChannelFactory factory = new Ftp.SocketChannelFactory();
                    factory.proxy = resolveProxy(item);
                    DownloadEngine.Request req = buildRequest(item, queue);
                    runner = new Ftp.Runner(item.url, factory, sink,
                            item.connections, item.speedLimit, limiters,
                            req.username, req.password, item.protoState,
                            protoEvents(item, self));
                } else {
                    throw new IOException("unknown download kind: " + item.kind);
                }
            }
            self[0] = runner;
            if (!claimEngine(item, runner)) {
                // Paused/trashed during connecting: runner never starts, so
                // it will not close the sinks it owns — do it here.
                try { if (sink != null) sink.close(); } catch (Exception ignored) {}
                try { if (audioSink != null) audioSink.close(); }
                catch (Exception ignored) {}
                return;
            }
        } catch (IOException | RuntimeException e) {
            // Runner construction failed after a sink was opened: the
            // runner that would own/close it never exists.
            try { if (sink != null) sink.close(); } catch (Exception ignored) {}
            try { if (audioSink != null) audioSink.close(); } catch (Exception ignored) {}
            throw e;
        }
        DownloadItem row = freshRow(item);
        row.status = "downloading";
        db.update(row);
        syncCaptured(item, row);
        runner.start();
        DownloadService.start(ctx);
    }

    /** Separate audio file next to the video ("<name>.audio.m4a"). */
    private void createExtraTarget(DownloadItem item) throws IOException {
        String name = item.fileName;
        int dot = name.lastIndexOf('.');
        String stem = dot > 0 ? name.substring(0, dot) : name;
        String audioName = stem + ".audio."
                + ("hls".equals(item.kind) ? "ts" : "m4a");
        String customUri = settings.customFolderUri();
        List<Category> cats = db.categories();
        Category cat = null;
        for (Category c : cats) if (c.key.equals(item.categoryId)) cat = c;
        String folder = settings.useCategoryFolders() && cat != null
                ? Storage.categoryFolderName(cat.name) : "";
        if (cat != null && cat.saveDir != null && !cat.saveDir.isEmpty())
            customUri = cat.saveDir;
        if (customUri != null && !customUri.isEmpty()) {
            String label = settings.customFolderName();
            if (label.isEmpty()) label = "Custom folder";
            Storage.Target t = Storage.createSaf(ctx, Uri.parse(customUri),
                    folder, audioName, label);
            if (t != null) item.extraUri = t.uri.toString();
        } else {
            Storage.Target t = Storage.createMediaStore(ctx, folder, audioName);
            if (t != null) item.extraUri = t.uri.toString();
        }
    }

    // ------------------------------------------------------------- torrents
    public java.io.File torrentContentDir() {
        java.io.File base = ctx.getExternalFilesDir(null);
        if (base == null) base = ctx.getFilesDir();
        java.io.File dir = new java.io.File(base, "Prism");
        dir.mkdirs();
        return dir;
    }

    private TorrentEngine buildTorrentEngine(DownloadItem item,
                                             List<RateLimiter> limiters,
                                             boolean metadataOnly,
                                             Runner[] self)
            throws IOException {
        Map<String, String> state = Proto.decodeState(item.protoState);
        TorrentEngine.Config config = new TorrentEngine.Config();
        config.metadataOnly = metadataOnly;
        config.resumeState = item.protoState;
        config.contentDir = torrentContentDir();
        config.flat = settings.torrentNoFolder();
        config.fetcher = fetcherFor(item);
        config.maxPeers = Math.max(1, settings.torrentMaxPeers());
        config.listenPort = settings.torrentPort();
        config.dhtEnabled = settings.torrentDht();
        config.pexEnabled = settings.torrentPex();
        config.portMapEnabled = settings.torrentPortMap();
        config.uploadLimit = settings.torrentUploadLimit();
        config.seedRatioLimit = settings.torrentSeedRatio();
        config.seedMinutesLimit = settings.torrentSeedMinutes();
        if (settings.torrentProxy()) config.proxy = resolveProxy(item);
        for (String tracker : settings.torrentTrackers().split("[\n,]+"))
            if (!tracker.trim().isEmpty()) config.extraTrackers.add(tracker.trim());
        String torrentFile = state.getOrDefault("torrentFile", "");
        if (!torrentFile.isEmpty()) {
            java.io.File file = new java.io.File(torrentFile);
            if (file.exists()) {
                config.meta = Torrent.parse(java.nio.file.Files.readAllBytes(
                        file.toPath()));
            }
        }
        if (config.meta == null && item.url != null
                && item.url.startsWith("magnet:")) {
            config.magnet = Torrent.parseMagnet(item.url);
        }
        if (config.meta == null && config.magnet == null)
            throw new IOException("torrent metadata is missing");
        TorrentEngine engine = new TorrentEngine(config, item.speedLimit,
                limiters, protoEvents(item, self));
        self[0] = engine;
        engine.metadataListener = meta -> {
            DownloadItem row = freshRow(item);
            row.fileName = meta.name;
            row.infoHash = meta.infoHashHex();
            row.totalSize = new Torrent.Picker(meta,
                    engine.priorities() == null
                            ? allNormal(meta) : engine.priorities())
                    .wantedBytes();
            java.io.File dir = torrentContentDir();
            row.savePath = new java.io.File(dir, meta.name).getAbsolutePath();
            row.targetUri = Uri.fromFile(new java.io.File(dir, meta.name))
                    .toString();
            if (row.id > 0) db.update(row);
            syncCaptured(item, row);
            item.infoHash = row.infoHash;
            notifyChanged();
        };
        return engine;
    }

    static int[] allNormal(Torrent.Meta meta) {
        int[] priorities = new int[meta.files.size()];
        Arrays.fill(priorities, 1);
        return priorities;
    }

    /** Add a magnet link (metadata fetched by the engine / dialog first). */
    public DownloadItem addMagnet(String magnetUri, int[] priorities,
                                  String categoryId, long queueId,
                                  boolean startNow) throws IOException {
        Torrent.Magnet magnet = Torrent.parseMagnet(magnetUri);
        DownloadItem d = new DownloadItem();
        d.url = magnetUri.trim();
        d.kind = "torrent";
        d.fileName = magnet.name.isEmpty() ? "Magnet link" : magnet.name;
        d.infoHash = magnet.infoHash == null ? "" : Proto.hex(magnet.infoHash);
        d.totalSize = magnet.exactLength;
        d.categoryId = categoryId == null ? "other" : categoryId;
        d.queueId = queueId;
        d.connections = settings.defaultConnections();
        d.resumable = true;
        if (priorities != null) {
            Map<String, String> state = new LinkedHashMap<>();
            StringBuilder b = new StringBuilder();
            for (int p : priorities) {
                if (b.length() > 0) b.append(',');
                b.append(p);
            }
            state.put("priorities", b.toString());
            d.protoState = Proto.encodeState(state);
        }
        d.status = startNow ? "queued" : "paused";
        d.addedAt = System.currentTimeMillis();
        d.savePath = torrentContentDir().getAbsolutePath();
        db.insert(d);
        notifyChanged();
        pump();
        return d;
    }

    /** Add a .torrent file's bytes; the file is kept in app storage. */
    public DownloadItem addTorrentBytes(byte[] bytes, int[] priorities,
                                        String categoryId, long queueId,
                                        boolean startNow) throws IOException {
        Torrent.Meta meta = Torrent.parse(bytes);
        java.io.File dir = new java.io.File(ctx.getFilesDir(), "torrents");
        dir.mkdirs();
        java.io.File file = new java.io.File(dir,
                (meta.infoHashHex().isEmpty() ? "v2" : meta.infoHashHex())
                        + ".torrent");
        java.nio.file.Files.write(file.toPath(), bytes);
        DownloadItem d = new DownloadItem();
        d.url = "magnet:?xt=urn:btih:" + meta.infoHashHex()
                + "&dn=" + Uri.encode(meta.name);
        d.kind = "torrent";
        d.fileName = meta.name;
        d.infoHash = meta.infoHashHex();
        int[] effective = priorities == null ? allNormal(meta) : priorities;
        d.totalSize = new Torrent.Picker(meta, effective).wantedBytes();
        d.categoryId = categoryId == null ? "other" : categoryId;
        d.queueId = queueId;
        d.connections = settings.defaultConnections();
        d.resumable = true;
        Map<String, String> state = new LinkedHashMap<>();
        state.put("torrentFile", file.getAbsolutePath());
        StringBuilder b = new StringBuilder();
        for (int p : effective) {
            if (b.length() > 0) b.append(',');
            b.append(p);
        }
        state.put("priorities", b.toString());
        d.protoState = Proto.encodeState(state);
        d.status = startNow ? "queued" : "paused";
        d.addedAt = System.currentTimeMillis();
        d.savePath = new java.io.File(torrentContentDir(), meta.name)
                .getAbsolutePath();
        d.targetUri = Uri.fromFile(new java.io.File(torrentContentDir(),
                meta.name)).toString();
        db.insert(d);
        notifyChanged();
        pump();
        return d;
    }

    public interface MetadataCallback {
        void done(Torrent.Meta meta, String error);
    }

    /** Fetch magnet metadata for the Add torrent dialog (file choice). */
    public Runner fetchTorrentMetadata(String magnetUri, MetadataCallback cb) {
        DownloadItem temp = new DownloadItem();
        temp.url = magnetUri;
        temp.kind = "torrent";
        temp.connections = settings.defaultConnections();
        try {
            TorrentEngine engine = buildTorrentEngine(temp,
                    new ArrayList<>(), true, new Runner[1]);
            engine.metadataListener = meta -> cb.done(meta, null);
            engine.start();
            return engine;
        } catch (Exception e) {
            cb.done(null, String.valueOf(e.getMessage()));
            return null;
        }
    }

    /** Change file selection/priorities, live when running. */
    public void setTorrentPriorities(long id, int[] priorities) {
        DownloadItem d = db.download(id);
        if (d == null) return;
        Map<String, String> state = Proto.decodeState(d.protoState);
        StringBuilder b = new StringBuilder();
        for (int p : priorities) {
            if (b.length() > 0) b.append(',');
            b.append(p);
        }
        state.put("priorities", b.toString());
        d.protoState = Proto.encodeState(state);
        db.update(d);
        TorrentEngine engine = torrentEngine(id);
        if (engine != null) engine.setPriorities(priorities);
        notifyChanged();
    }

    /** Torrent metadata for details/file-choice, from state or .torrent. */
    public Torrent.Meta torrentMeta(DownloadItem item) {
        TorrentEngine engine = torrentEngine(item.id);
        if (engine != null && engine.meta() != null) return engine.meta();
        Map<String, String> state = Proto.decodeState(item.protoState);
        try {
            String torrentFile = state.getOrDefault("torrentFile", "");
            if (!torrentFile.isEmpty()) {
                java.io.File file = new java.io.File(torrentFile);
                if (file.exists()) return Torrent.parse(
                        java.nio.file.Files.readAllBytes(file.toPath()));
            }
            String meta = state.getOrDefault("meta", "");
            if (!meta.isEmpty()) return Torrent.parseInfo(Proto.unb64(meta));
        } catch (Exception ignored) {}
        return null;
    }

    /** True when an async start must not launch: row deleted/trashed, or
     *  paused during "connecting" with no later Resume tap. */
    private boolean startAborted(DownloadItem item) {
        DownloadItem fresh = db.download(item.id);
        if (fresh == null || fresh.status.equals("trashed")) return true;
        return fresh.status.equals("paused")
                && !control.hasPendingResume(item.id);
    }

    /**
     * Atomically (vs pause/resume taps) install a runner as the item's
     * engine. False = aborted (paused/trashed during connecting, or a
     * live engine already owns the item — never two engines per file).
     */
    private boolean claimEngine(DownloadItem item, Runner runner) {
        synchronized (this) {
            if (startAborted(item)) return false;
            Runner old = engines.get(item.id);
            if (old != null && old != runner && old.isRunning()) return false;
            engines.put(item.id, runner);
            control.consumePendingResume(item.id); // intent satisfied
            return true;
        }
    }

    /** This runner still owns the row (no newer start replaced it). */
    private boolean isCurrentRunner(DownloadItem item, Runner self) {
        Runner cur = engines.get(item.id);
        return cur == self || (cur == null && !control.isStarting(item.id));
    }

    /**
     * Identity-checked terminal claim: removes only this runner from the
     * map. A stale runner (replaced by a newer start) must not remove
     * the new engine or overwrite its status — that left downloads
     * "paused"/"downloading" with no engine behind them. Callers hold
     * synchronized(this) across claim + status write + pump so a Resume
     * tap cannot slip between removal and the status landing.
     */
    private boolean claimTerminal(DownloadItem item, Runner self) {
        if (engines.get(item.id) == self) {
            engines.remove(item.id);
            return true;
        }
        // Strict identity: a detached/stale runner (watchdog force-stop,
        // replaced start) must never overwrite the row. The old
        // "no current runner" fallback let exactly that happen.
        return false;
    }

    /** Fresh row (captured item objects go stale across pause/resume). */
    private DownloadItem freshRow(DownloadItem item) {
        DownloadItem fresh = db.download(item.id);
        return fresh != null ? fresh : item;
    }

    /** Copy the row's status back into the captured item for observers. */
    private static void syncCaptured(DownloadItem item, DownloadItem row) {
        item.status = row.status;
        item.downloaded = row.downloaded;
        item.totalSize = row.totalSize;
        item.error = row.error;
        item.targetUri = row.targetUri;
        item.savePath = row.savePath;
        item.fileName = row.fileName;
    }

    private void startEngine(final DownloadItem item, DownloadQueue queue) {
        if (!control.markStarting(item.id)) return; // start already in flight
        item.status = "connecting";
        db.update(item);
        io.execute(() -> {
            Sink sink = null;
            boolean engineClaimed = false;
            try {
                // Pause/trash/delete during "connecting" (before the engine
                // exists) must win over this async start.
                if (startAborted(item)) return;
                if ("video".equals(item.kind) || "media".equals(item.kind)) {
                    startMediaJob(item, queue);
                    return;
                }
                if (!"http".equals(item.kind)) {
                    startProto(item, queue);
                    return;
                }
                // Resolve/create the target file on first start.
                if (item.targetUri == null || item.targetUri.isEmpty() || !Storage.exists(ctx, item.targetUri)) {
                    // Fresh empty target: persisted segments would resume
                    // into sparse zeros = silent corruption. Start clean.
                    if (!item.segments.isEmpty() || item.downloaded > 0) {
                        item.segments = ""; item.downloaded = 0;
                    }
                    createTarget(item);
                    if (item.targetUri == null) throw new IOException("Cannot create file");
                    db.update(item);
                }
                if (item.totalSize > 0) {
                    long free = Storage.freeSpace();
                    if (free >= 0 && free < item.totalSize - item.downloaded)
                        throw new IOException("Not enough free space on this "
                                + "device for this download.");
                }
                DownloadEngine.Request req = buildRequest(item, queue);
                if (!item.segments.isEmpty() && item.totalSize > 0) {
                    DownloadEngine.ResumeState r = new DownloadEngine.ResumeState();
                    r.finalUrl = emptyToNull(item.finalUrl);
                    r.etag = emptyToNull(item.etag);
                    r.lastModified = emptyToNull(item.lastModified);
                    r.fileName = item.fileName;
                    r.totalSize = item.totalSize; r.resumable = item.resumable;
                    r.segments = DownloadEngine.ResumeState.parseSegments(item.segments);
                    req.resume = r;
                }
                sink = Storage.openSink(ctx, Uri.parse(item.targetUri));
                final DownloadEngine[] self = new DownloadEngine[1];
                DownloadEngine engine = new DownloadEngine(req, sink, new DownloadEngine.Listener() {
                    @Override public void onProbed(DownloadEngine.ProbeInfo p) {
                        synchronized (Manager.this) {
                            if (!isCurrentRunner(item, self[0])) return;
                            DownloadItem row = freshRow(item);
                            row.finalUrl = p.finalUrl; row.etag = p.etag;
                            row.lastModified = p.lastModified;
                            row.resumable = p.resumable;
                            if (p.totalSize > 0) row.totalSize = p.totalSize;
                            if (!row.status.equals("trashed")
                                    && !row.status.equals("paused"))
                                row.status = "downloading";
                            db.update(row);
                            syncCaptured(item, row);
                            item.finalUrl = row.finalUrl; item.etag = row.etag;
                            item.lastModified = row.lastModified;
                            item.resumable = row.resumable;
                        }
                        notifyChanged();
                    }
                    @Override public void onProgress(long done, long total, long speed, int conns) {
                        item.downloaded = done; item.speedBps = speed; item.activeConnections = conns;
                        if (total > 0) item.totalSize = total;
                        notifyChanged();
                    }
                    @Override public void onCheckpoint(DownloadEngine.ResumeState s) {
                        synchronized (Manager.this) {
                            if (isCurrentRunner(item, self[0]))
                                persistState(item, s);
                        }
                    }
                    @Override public void onCompleted(long total) {
                        String checksum;
                        synchronized (Manager.this) {
                            if (!claimTerminal(item, self[0])) return;
                            control.clear(item.id);
                            DownloadItem row = freshRow(item);
                            row.downloaded = row.totalSize > 0 ? row.totalSize
                                    : Math.max(0, total);
                            if (!row.status.equals("trashed")) {
                                row.status = "completed";
                                row.finishedAt = System.currentTimeMillis();
                            }
                            row.speedBps = 0; row.error = "";
                            finalizeTarget(row);
                            db.update(row);
                            syncCaptured(item, row);
                            checksum = row.checksum;
                            for (Observer o : observers) o.onCompleted(item);
                            notifyChanged(); pump();
                            checkQueueDrained(item.queueId);
                        }
                        if (settings.verifyChecksums()
                                && Checksum.parse(checksum) != null)
                            verifyChecksum(item.id, null);
                    }
                    @Override public void onPaused(DownloadEngine.ResumeState s) {
                        synchronized (Manager.this) {
                            if (!claimTerminal(item, self[0])) return;
                            DownloadItem row = freshRow(item);
                            applyResumeState(item, row, s);
                            if (!row.status.equals("trashed")) {
                                // Resume tapped while winding down: go
                                // straight back to queued, never strand
                                // the download in paused.
                                row.status = control.consumePendingResume(item.id)
                                        ? "queued" : "paused";
                            } else {
                                control.clear(item.id);
                            }
                            row.speedBps = 0;
                            db.update(row);
                            syncCaptured(item, row);
                            notifyChanged(); pump();
                        }
                    }
                    @Override public void onFailed(String error, boolean fatal) {
                        synchronized (Manager.this) {
                            if (!claimTerminal(item, self[0])) return;
                            DownloadItem row = freshRow(item);
                            boolean failed = applyFailure(row, error);
                            db.update(row);
                            syncCaptured(item, row);
                            if (failed)
                                for (Observer o : observers) o.onFailed(item);
                            notifyChanged(); pump();
                        }
                    }
                });
                self[0] = engine;
                if (!claimEngine(item, engine)) {
                    try { sink.close(); } catch (Exception ignored) {}
                    return;
                }
                engineClaimed = true;
                engine.start();
                DownloadService.start(ctx);
            } catch (Exception e) {
                if (!engineClaimed && sink != null) {
                    try { sink.close(); } catch (Exception ignored) {}
                }
                synchronized (Manager.this) {
                    DownloadItem row = freshRow(item);
                    boolean failed = applyFailure(row,
                            String.valueOf(e.getMessage()));
                    db.update(row);
                    syncCaptured(item, row);
                    if (failed)
                        for (Observer o : observers) o.onFailed(item);
                    notifyChanged(); pump();
                }
            } finally {
                control.clearStarting(item.id);
                reconcileAfterStart(item.id);
            }
        });
    }

    /**
     * After an async start task ends without launching (paused during
     * connecting, then resumed before the task noticed, etc.): if the
     * row still wants to run and no engine/start owns it, re-queue it
     * so the Resume tap is never lost.
     */
    private void reconcileAfterStart(long id) {
        synchronized (this) {
            if (isRunning(id) || control.isStarting(id)) return;
            DownloadItem row = db.download(id);
            if (row == null) return;
            if (row.status.equals("queued")
                    || row.status.equals("connecting")
                    || (row.status.equals("paused")
                        && control.hasPendingResume(id))) {
                control.consumePendingResume(id);
                row.status = "queued";
                db.update(row);
                pump();
            }
        }
    }

    private static String emptyToNull(String s) {
        return s == null || s.trim().isEmpty() ? null : s;
    }

    /**
     * Checkpoint into the fresh row: never overwrite status (a pause or
     * trash recorded meanwhile must survive), never wipe segments or
     * validators with an empty state from a run that died connecting.
     */
    private void persistState(DownloadItem item, DownloadEngine.ResumeState s) {
        synchronized (this) {
            DownloadItem row = db.download(item.id);
            if (row == null) return;
            applyResumeState(item, row, s);
            // Partial write: a concurrent edit (name, queue, limits...)
            // must not be clobbered by this checkpoint's stale row.
            db.updateCheckpoint(row.id, row.finalUrl, row.etag, row.lastModified,
                    row.totalSize, row.resumable, row.segments, row.downloaded);
        }
    }

    /** Merge a resume state into a fresh row (no DB write). */
    private void applyResumeState(DownloadItem item, DownloadItem row,
                                  DownloadEngine.ResumeState s) {
        String segments = s.serializeSegments();
        if (!segments.isEmpty() || row.segments.isEmpty())
            row.segments = segments;
        long done = 0;
        for (Segment seg : s.segments) done += seg.downloaded();
        if (done > 0 || row.downloaded == 0) row.downloaded = done;
        if (s.totalSize > 0) row.totalSize = s.totalSize;
        if (emptyToNull(s.etag) != null) row.etag = s.etag;
        if (emptyToNull(s.lastModified) != null) row.lastModified = s.lastModified;
        if (emptyToNull(s.finalUrl) != null) row.finalUrl = s.finalUrl;
        row.resumable = s.resumable;
        item.segments = row.segments;
        item.downloaded = row.downloaded;
        item.totalSize = row.totalSize;
        item.etag = row.etag;
        item.lastModified = row.lastModified;
        item.finalUrl = row.finalUrl;
        item.resumable = row.resumable;
        item.status = row.status;
    }


    // ------------------------------------------------------- Phase 4 media
    /** Enqueue a video/MP3 job (kind=video); state is the options snapshot. */
    public DownloadItem addVideo(DownloadItem d, boolean startNow) {
        d.kind = "video";
        d.connections = Math.max(1, Math.min(settings.maxConnections(), d.connections));
        if (d.description == null) d.description = "";
        d.status = startNow ? "queued" : "paused";
        d.addedAt = System.currentTimeMillis();
        d.resumable = true;
        db.insert(d);
        notifyChanged();
        pump();
        return d;
    }

    /** Enqueue a media/archive tool job (kind=media, one at a time). */
    public DownloadItem addMediaJob(DownloadItem d) {
        d.kind = "media";
        d.connections = 1;
        if (d.description == null) d.description = "";
        d.status = "queued";
        d.addedAt = System.currentTimeMillis();
        d.totalSize = 100;
        db.insert(d);
        notifyChanged();
        pump();
        return d;
    }

    private Proto.Events mediaEvents(final DownloadItem item,
                                     final Runner[] self) {
        return new Proto.Events() {
            @Override public void onProbed(long total, boolean resumable) {
                synchronized (Manager.this) {
                    if (!isCurrentRunner(item, self[0])) return;
                    DownloadItem row = freshRow(item);
                    if (total > 0) row.totalSize = total;
                    row.resumable = resumable;
                    if (!row.isFinished()
                            && !row.status.equals("trashed")
                            && !row.status.equals("paused"))
                        row.status = "downloading";
                    db.update(row);
                    syncCaptured(item, row);
                    item.resumable = row.resumable;
                }
                notifyChanged();
            }
            @Override public void onProgress(long done, long total, long speed,
                                             int conns, long uploaded) {
                item.downloaded = done;
                if (total > 0) item.totalSize = total;
                item.speedBps = speed;
                item.activeConnections = conns;
                notifyChanged();
            }
            @Override public void onCheckpoint(String state) {
                synchronized (Manager.this) {
                    if (!isCurrentRunner(item, self[0])) return;
                    DownloadItem row = freshRow(item);
                    if (state != null && !state.isEmpty())
                        row.protoState = state;
                    row.downloaded = Math.max(row.downloaded, item.downloaded);
                    if (item.totalSize > 0) row.totalSize = item.totalSize;
                    db.updateProtoCheckpoint(row.id, row.protoState,
                            row.downloaded, row.totalSize);
                    item.protoState = row.protoState;
                    item.status = row.status;
                }
            }
            @Override public void onCompleted(long total) {
                String checksum;
                synchronized (Manager.this) {
                    if (!isCurrentRunner(item, self[0])) return;
                    DownloadItem row = freshRow(item);
                    control.clear(item.id);
                    if (!row.status.equals("trashed")) {
                        if (total > 0) row.totalSize = total;
                        row.downloaded = row.totalSize > 0 ? row.totalSize
                                : Math.max(0, total);
                        row.status = "completed";
                        row.finishedAt = System.currentTimeMillis();
                    }
                    row.speedBps = 0; row.error = "";
                    db.update(row);
                    syncCaptured(item, row);
                    checksum = row.checksum;
                    for (Observer o : observers) o.onCompleted(item);
                    notifyChanged(); pump();
                    checkQueueDrained(row.queueId);
                }
                if (settings.verifyChecksums()
                        && Checksum.parse(checksum) != null)
                    verifyChecksum(item.id, null);
            }
            @Override public void onPaused(String state) {
                synchronized (Manager.this) {
                    if (!isCurrentRunner(item, self[0])) return;
                    DownloadItem row = freshRow(item);
                    if (state != null && !state.isEmpty())
                        row.protoState = state;
                    if (!row.status.equals("trashed") && !row.isFinished()) {
                        row.status = control.consumePendingResume(item.id)
                                ? "queued" : "paused";
                    } else {
                        control.clear(item.id);
                    }
                    row.speedBps = 0;
                    db.update(row);
                    syncCaptured(item, row);
                    item.protoState = row.protoState;
                    notifyChanged(); pump();
                }
            }
            @Override public void onFailed(String error) {
                synchronized (Manager.this) {
                    if (!isCurrentRunner(item, self[0])) return;
                    DownloadItem row = freshRow(item);
                    boolean failed = applyFailure(row, error);
                    db.update(row);
                    syncCaptured(item, row);
                    if (failed)
                        for (Observer o : observers) o.onFailed(item);
                    notifyChanged(); pump();
                }
            }
            @Override public void onStopped() {
                synchronized (Manager.this) {
                    if (!claimTerminal(item, self[0])) return;
                    DownloadItem row = freshRow(item);
                    if (row.isActive()) {
                        row.status = control.consumePendingResume(item.id)
                                ? "queued" : "paused";
                    }
                    row.speedBps = 0;
                    row.activeConnections = 0;
                    db.update(row);
                    syncCaptured(item, row);
                    notifyChanged(); pump();
                }
            }
        };
    }

    private void startMediaJob(DownloadItem item, DownloadQueue queue) {
        List<RateLimiter> limiters = Arrays.asList(queueLimiter(queue),
                globalLimiter);
        final Runner[] self = new Runner[1];
        Runner runner = "video".equals(item.kind)
                ? new MediaJobs.VideoRunner(this, item, limiters,
                        mediaEvents(item, self))
                : new MediaJobs.MediaRunner(this, item, limiters,
                        mediaEvents(item, self));
        self[0] = runner;
        if (!claimEngine(item, runner)) return;
        DownloadItem row = freshRow(item);
        row.status = "downloading";
        db.update(row);
        syncCaptured(item, row);
        runner.start();
        DownloadService.start(ctx);
    }

    /**
     * Publish a finished work file to Download/Prism[/category][/subFolder]
     * or the chosen SAF folder; returns the document/MediaStore URI.
     * Conflict setting rename applies; otherwise MediaStore/SAF uniquify.
     */
    public String publishFile(DownloadItem item, java.io.File file,
                              String fileName, String subFolder)
            throws IOException {
        List<Category> cats = db.categories();
        Category cat = null;
        for (Category c : cats) if (c.key.equals(item.categoryId)) cat = c;
        String folder = settings.useCategoryFolders() && cat != null
                ? Storage.categoryFolderName(cat.name) : "";
        if (subFolder != null && !subFolder.isEmpty())
            folder = folder.isEmpty() ? subFolder : folder + "/" + subFolder;
        String customUri = settings.customFolderUri();
        if (cat != null && cat.saveDir != null && !cat.saveDir.isEmpty())
            customUri = cat.saveDir;
        String name = DownloadEngine.sanitize(fileName);
        Storage.Target target;
        if (customUri != null && !customUri.isEmpty()) {
            Uri tree = Uri.parse(customUri);
            Uri dir = android.provider.DocumentsContract
                    .buildDocumentUriUsingTree(tree,
                            android.provider.DocumentsContract
                                    .getTreeDocumentId(tree));
            for (String part : folder.split("/")) {
                if (part.isEmpty() || part.equals(".") || part.equals("..")) continue;
                Uri sub = Storage.safChildDirIn(ctx, tree, dir, part);
                if (sub != null) dir = sub;
            }
            if (settings.conflict().equals("rename")) {
                final Uri dirF = dir;
                name = Storage.uniqueName(name,
                        n -> Storage.safExists(ctx, tree, dirF, n));
            }
            target = Storage.createSafIn(ctx, tree, dir, name,
                    settings.customFolderName().isEmpty()
                            ? "Custom folder" : settings.customFolderName());
            if (target == null) throw new IOException("cannot create file");
            try {
                copyToUri(file, target.uri);
            } catch (IOException | RuntimeException e) {
                Storage.delete(ctx, target.uri.toString()); // no orphan
                throw e;
            }
            Uri renamed = Storage.finishSaf(ctx, tree, target.uri, name);
            item.savePath = target.displayPath;
            return renamed.toString();
        }
        String rel = "Download/Prism" + (folder.isEmpty() ? "" : "/" + folder);
        if (settings.conflict().equals("rename"))
            name = Storage.uniqueName(name,
                    n -> Storage.mediaStoreExists(ctx, rel, n));
        target = Storage.createMediaStorePath(ctx, rel, name);
        if (target == null) throw new IOException("cannot create file");
        try {
            copyToUri(file, target.uri);
        } catch (IOException | RuntimeException e) {
            Storage.delete(ctx, target.uri.toString()); // no orphan
            throw e;
        }
        Storage.finishMediaStore(ctx, target.uri);
        item.savePath = target.displayPath;
        return target.uri.toString();
    }

    /** Publish an extracted folder tree; returns first file URI. */
    public String publishTree(DownloadItem item, java.io.File dir,
                              String folder, long[] publishedBytes)
            throws IOException {
        String[] first = {null};
        publishTreeInto(item, dir, folder, first, publishedBytes);
        return first[0] == null ? "" : first[0];
    }

    private void publishTreeInto(DownloadItem item, java.io.File dir,
                                 String folder, String[] first,
                                 long[] publishedBytes) throws IOException {
        java.io.File[] children = dir.listFiles();
        if (children == null) return;
        Arrays.sort(children, Comparator.comparing(java.io.File::getName));
        for (java.io.File child : children) {
            if (child.isDirectory()) {
                publishTreeInto(item, child, folder + "/" + child.getName(),
                        first, publishedBytes);
            } else {
                String uri = publishFile(item, child, child.getName(), folder);
                if (first[0] == null) first[0] = uri;
                publishedBytes[0] += child.length();
            }
        }
    }

    private void copyToUri(java.io.File file, Uri uri) throws IOException {
        try (InputStream in = new BufferedInputStream(
                     new java.io.FileInputStream(file));
             OutputStream out = new BufferedOutputStream(
                     ctx.getContentResolver().openOutputStream(uri, "wt"))) {
            if (out == null) throw new IOException("cannot open output");
            Tools.copy(in, out);
        }
    }

    // ------------------------------------------------ HLS/DASH mux (Phase 4)
    private boolean needsMux(DownloadItem item) {
        boolean separateAudio = item.extraUri != null && !item.extraUri.isEmpty()
                && Storage.length(ctx, item.extraUri) > 0;
        boolean remux = settings.videoRemuxToMp4()
                && (item.fileName.toLowerCase(Locale.ROOT).endsWith(".ts")
                        || item.fileName.toLowerCase(Locale.ROOT).endsWith(".mkv"));
        return (separateAudio || remux) && Tools.bundled(ctx);
    }

    /**
     * Mux separate HLS/DASH audio into one MP4/MKV with bundled ffmpeg;
     * on any failure keep the separate files with their clear
     * ".audio.*" naming (documented fallback).
     */
    private void muxStreamOutput(DownloadItem item, long total) {
        boolean separateAudio = item.extraUri != null && !item.extraUri.isEmpty()
                && Storage.length(ctx, item.extraUri) > 0;
        java.io.File work = null;
        try {
            Tools.ensure(ctx);
            work = Tools.workDir(ctx, item.id);
            java.io.File video = new java.io.File(work,
                    "in-video." + Models.extensionOf(item.fileName));
            copyUriToFile(Uri.parse(item.targetUri), video);
            String container = settings.videoContainer();
            if (!container.equals("mkv")) container = "mp4";
            String stem = item.fileName;
            int dot = stem.lastIndexOf('.');
            if (dot > 0) stem = stem.substring(0, dot);
            String outName = stem + "." + container;
            java.io.File output = new java.io.File(work, outName);
            List<String> args;
            if (separateAudio) {
                java.io.File audio = new java.io.File(work,
                        "in-audio." + ("hls".equals(item.kind) ? "ts" : "m4a"));
                copyUriToFile(Uri.parse(item.extraUri), audio);
                com.sepehr.prism.media.Ffmpeg.MuxSpec spec =
                        new com.sepehr.prism.media.Ffmpeg.MuxSpec();
                spec.videoPath = video.getAbsolutePath();
                spec.audioPath = audio.getAbsolutePath();
                spec.container = container;
                spec.outputPath = output.getAbsolutePath();
                args = com.sepehr.prism.media.Ffmpeg.muxArgs(spec);
            } else {
                outName = stem + ".mp4";
                output = new java.io.File(work, outName);
                args = com.sepehr.prism.media.Ffmpeg.remuxMp4Args(
                        video.getAbsolutePath(), output.getAbsolutePath());
            }
            Tools.Result r = Tools.runSync(ctx, Tools.ffmpegArgv(ctx, args),
                    work, null);
            if (r.exitCode != 0 || !output.exists() || output.length() == 0)
                throw new IOException("ffmpeg mux failed");
            String oldTarget = item.targetUri;
            String oldExtra = item.extraUri;
            item.fileName = outName;
            item.targetUri = publishFile(item, output, outName, "");
            item.extraUri = "";
            if (separateAudio) {
                Storage.delete(ctx, oldTarget);
                Storage.delete(ctx, oldExtra);
            } else if (!settings.videoRemoveAfterRemux()) {
                // keep original as the extra file reference
                item.extraUri = oldTarget;
            } else {
                Storage.delete(ctx, oldTarget);
            }
            completeMuxed(item, output.length());
        } catch (Exception e) {
            // Fallback: separate files stay, download still completes.
            completeMuxed(item, total);
        } finally {
            if (work != null) Tools.deleteTree(work);
        }
    }

    private void completeMuxed(DownloadItem item, long total) {
        synchronized (this) {
            DownloadItem row = freshRow(item);
            if (row.status.equals("trashed")) return;
            // muxStreamOutput may have published a new target/name.
            row.targetUri = item.targetUri;
            row.extraUri = item.extraUri;
            row.fileName = item.fileName;
            row.savePath = item.savePath;
            if (total > 0) row.totalSize = total;
            row.downloaded = row.totalSize > 0 ? row.totalSize : Math.max(0, total);
            row.status = "completed";
            row.finishedAt = System.currentTimeMillis();
            row.speedBps = 0; row.error = "";
            finalizeTarget(row);
            if (row.extraUri != null && !row.extraUri.isEmpty()
                    && Storage.length(ctx, row.extraUri) == 0) {
                Storage.delete(ctx, row.extraUri);
                row.extraUri = "";
            }
            db.update(row);
            syncCaptured(item, row);
            item.extraUri = row.extraUri;
            for (Observer o : observers) o.onCompleted(item);
            notifyChanged(); pump();
            checkQueueDrained(row.queueId);
        }
    }

    private void copyUriToFile(Uri uri, java.io.File dest) throws IOException {
        try (InputStream in = ctx.getContentResolver().openInputStream(uri);
             OutputStream out = new BufferedOutputStream(
                     new java.io.FileOutputStream(dest))) {
            if (in == null) throw new IOException("cannot open " + uri);
            Tools.copy(in, out);
        }
    }

    private void createTarget(DownloadItem item) throws IOException {
        List<Category> cats = db.categories();
        Category cat = null;
        for (Category c : cats) if (c.key.equals(item.categoryId)) cat = c;
        String folder = settings.useCategoryFolders() && cat != null
                ? Storage.categoryFolderName(cat.name) : "";
        // Phase 5: an explicit save subfolder (model/receive folder) wins
        // over the category folder; a tree snapshot on the item wins over
        // the global custom folder.
        boolean explicit = item.saveSubdir != null && !item.saveSubdir.isEmpty();
        if (explicit) folder = item.saveSubdir;
        String customUri = itemTreeUri(item);
        String label = itemTreeLabel(item);
        if (customUri.isEmpty()) {
            customUri = settings.customFolderUri();
            label = settings.customFolderName();
            if (!explicit && cat != null && cat.saveDir != null
                    && !cat.saveDir.isEmpty()) customUri = cat.saveDir;
        }
        if (label == null || label.isEmpty()) label = "Custom folder";
        String name = DownloadEngine.sanitize(item.fileName);
        boolean overwrite = "overwrite".equals(item.conflictMode);
        boolean rename = !overwrite && settings.conflict().equals("rename");
        try {
            if (customUri != null && !customUri.isEmpty()) {
                Uri tree = Uri.parse(customUri);
                Uri dir = Storage.safDirPath(ctx, tree, folder, true);
                if (dir == null)
                    throw new IOException("Cannot create the folder. "
                            + "Pick the folder again in Settings.");
                if (overwrite) {
                    Uri old = Storage.safChild(ctx, tree, dir, name);
                    if (old != null) Storage.delete(ctx, old.toString());
                    Uri part = Storage.safChild(ctx, tree, dir, name + ".prismpart");
                    if (part != null) Storage.delete(ctx, part.toString());
                } else if (rename) {
                    final Uri dirF = dir;
                    name = Storage.uniqueName(name,
                            n -> Storage.safExists(ctx, tree, dirF, n)
                                    || Storage.safExists(ctx, tree, dirF,
                                            n + ".prismpart"));
                    item.fileName = name;
                }
                Storage.Target t = Storage.createSafIn(ctx, tree, dir, name,
                        label + (folder.isEmpty() ? "" : "/" + folder));
                if (t != null) {
                    item.targetUri = t.uri.toString();
                    item.savePath = t.displayPath;
                }
            } else {
                String rel = "Download/Prism"
                        + (folder.isEmpty() ? "" : "/" + folder);
                if (overwrite)
                    Storage.deleteMediaStorePath(ctx, rel, name);
                else if (rename) {
                    name = Storage.uniqueName(name,
                            n -> Storage.mediaStoreExists(ctx, rel, n));
                    item.fileName = name;
                }
                Storage.Target t = Storage.createMediaStorePath(ctx, rel, name);
                if (t != null) {
                    item.targetUri = t.uri.toString();
                    item.savePath = t.displayPath;
                }
            }
        } catch (SecurityException e) {
            throw new IOException("Permission denied for the chosen folder. "
                    + "Pick it again in Settings, then resume.");
        }
        if (item.targetUri == null)
            throw new IOException("Cannot create the file. "
                    + "Check free space and the chosen folder.");
    }

    private void finalizeTarget(DownloadItem item) {
        if (item.targetUri == null) return;
        Uri uri = Uri.parse(item.targetUri);
        if (android.provider.DocumentsContract.isDocumentUri(ctx, uri)) {
            String customUri = itemTreeUri(item);
            if (customUri.isEmpty()) customUri = settings.customFolderUri();
            Uri tree = customUri.isEmpty() ? uri : Uri.parse(customUri);
            Uri renamed = Storage.finishSaf(ctx, tree, uri, item.fileName);
            item.targetUri = renamed.toString();
        } else {
            Storage.finishMediaStore(ctx, uri);
        }
    }
}
