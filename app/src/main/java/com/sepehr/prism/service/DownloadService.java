package com.sepehr.prism.service;

import android.app.*;
import android.content.*;
import android.graphics.drawable.Icon;
import android.net.Uri;
import android.os.*;
import com.sepehr.prism.R;
import com.sepehr.prism.core.HyperIslandPayload;
import com.sepehr.prism.core.NotificationPolicy;
import com.sepehr.prism.data.Models.DownloadItem;
import com.sepehr.prism.data.Storage;
import com.sepehr.prism.i18n.I18n;
import com.sepehr.prism.ui.DetailsActivity;
import com.sepehr.prism.ui.MainActivity;
import com.sepehr.prism.util.Format;
import java.util.*;

/**
 * Foreground service + the download notification system.
 *
 * One source of truth: Manager.liveItems() (DB rows merged with live
 * engine bytes/speed) drives both the app UI and every notification, so
 * percent, speed, ETA and state can never drift apart. A 1s tick
 * refreshes progress; state changes reconcile immediately (coalesced
 * 250ms). Identical re-posts are skipped by signature to avoid MIUI
 * flicker. Actions are state-correct (Pause while running, Resume
 * while paused/queued) and go through the same Manager methods as the
 * in-app buttons.
 *
 * Layout: exactly ONE ongoing notification (Notify.ID_SUMMARY) for
 * the whole app, updated in place — single download shows its name,
 * several show aggregate count/percent/speed with pause-all /
 * resume-all / cancel-all. No per-download children, no group.
 * Paused/queued-only -> same single notification, plain, service
 * stops. Completed/error are single in-place one-offs.
 *
 * Xiaomi: the primary notification also carries the HyperIsland focus
 * payload (see HyperIsland) and Android 16 Live Update attributes.
 */
public final class DownloadService extends Service implements Manager.Observer {
    public static final String ACTION_PAUSE = "com.sepehr.prism.PAUSE";
    public static final String ACTION_RESUME = "com.sepehr.prism.RESUME";
    public static final String ACTION_CANCEL = "com.sepehr.prism.CANCEL";
    public static final String ACTION_PAUSE_ALL = "com.sepehr.prism.PAUSE_ALL";
    public static final String ACTION_RESUME_ALL = "com.sepehr.prism.RESUME_ALL";
    public static final String ACTION_CANCEL_ALL = "com.sepehr.prism.CANCEL_ALL";
    public static final String ACTION_DISMISS_ALL = "com.sepehr.prism.DISMISS_ALL";

    private final Handler handler = new Handler(Looper.getMainLooper());
    private Manager manager;
    private boolean foreground;
    private boolean lastAnyActive;
    private boolean reconcilePending;
    private PowerManager.WakeLock wakeLock;
    /** notifId -> last posted signature (skip identical re-posts). */
    private final Map<Integer, String> signatures = new HashMap<>();
    /** notifId -> last post time / last state key (5s progress cap). */
    private final Map<Integer, Long> lastPostAt = new HashMap<>();
    private final Map<Integer, String> lastStateKey = new HashMap<>();
    /** Child notification ids currently posted by reconcile(). */
    private final Set<Integer> postedChildren = new HashSet<>();
    /** Paused downloads whose notification the user cancelled/dismissed:
     *  do not re-post until they run again. */
    private final Set<Long> dismissedPaused = new HashSet<>();

    private static volatile boolean running;

    public static void start(Context ctx) {
        if (running) return; // already reconciling on tick/onChanged
        try {
            Intent i = new Intent(ctx, DownloadService.class);
            if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i);
            else ctx.startService(i);
        } catch (Exception ignored) {}
    }

    @Override public void onCreate() {
        super.onCreate();
        running = true;
        manager = Manager.get(this);
        Notify.ensureChannels(this);
        manager.recover();
        manager.addObserver(this);
        // startForegroundService() contract: startForeground() within a
        // few seconds, with the REAL notification when work is active
        // (placeholder only until the first reconcile, same tick).
        if (!reconcile() && !foreground) satisfyFgsContractAndStop();
        handler.postDelayed(tick, 1000);
    }

    private final Runnable tick = new Runnable() {
        @Override public void run() {
            reconcile();
            updateWakeLock();
            if (shouldStop()) {
                stopForeground(true);
                foreground = false;
                signatures.remove(Notify.ID_SUMMARY); lastPostAt.remove(Notify.ID_SUMMARY); lastStateKey.remove(Notify.ID_SUMMARY);
                stopSelf();
                return;
            }
            handler.postDelayed(this, 1000);
        }
    };

    /** Stop when nothing runs, is starting, or can be admitted. Paused /
     *  queued-in-stopped-queue notifications stay as plain notifications
     *  (posted by reconcile) after the service stops. */
    private boolean shouldStop() {
        return !manager.anyRunning() && !manager.hasStarting()
                && !hasAdmissibleQueued();
    }

    private boolean hasAdmissibleQueued() {
        Set<Long> stopped = new HashSet<>();
        for (com.sepehr.prism.data.Models.DownloadQueue q : manager.db().queues())
            if (!q.running) stopped.add(q.id);
        for (DownloadItem d : manager.db().downloads())
            if (d.status.equals("queued") && !stopped.contains(d.queueId))
                return true;
        return false;
    }

    private void updateWakeLock() {
        try {
            if (manager.anyRunning()) {
                if (wakeLock == null) {
                    PowerManager pm = getSystemService(PowerManager.class);
                    if (pm != null) {
                        wakeLock = pm.newWakeLock(
                                PowerManager.PARTIAL_WAKE_LOCK, "prism:downloads");
                        wakeLock.setReferenceCounted(false);
                    }
                }
                if (wakeLock != null && !wakeLock.isHeld())
                    wakeLock.acquire(6L * 60 * 60 * 1000);
            } else if (wakeLock != null && wakeLock.isHeld()) {
                wakeLock.release();
            }
        } catch (Exception ignored) {}
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && intent.getAction() != null) {
            long id = intent.getLongExtra("id", -1);
            switch (intent.getAction()) {
                case ACTION_PAUSE: if (id >= 0) manager.pause(id); break;
                case ACTION_RESUME:
                    if (id >= 0) { dismissedPaused.remove(id); manager.resume(id); }
                    break;
                case ACTION_CANCEL:
                    if (id >= 0) {
                        // Cancel = stop + notification GONE. Remember the
                        // dismissal so reconcile/late progress callbacks
                        // cannot resurrect it (the reported bug: cancel
                        // left the notification sitting in the shade).
                        // Cleared only by an explicit Resume/start.
                        dismissedPaused.add(id);
                        manager.cancel(id);
                        Notify.cancel(this, Notify.idFor(id));
                        signatures.remove(Notify.idFor(id));
                        lastPostAt.remove(Notify.idFor(id));
                        lastStateKey.remove(Notify.idFor(id));
                        postedChildren.remove(Notify.idFor(id));
                    }
                    break;
                case ACTION_PAUSE_ALL: manager.stopAll(); break;
                case ACTION_CANCEL_ALL:
                    for (DownloadItem d : manager.liveItems())
                        if (d.isActive() || d.status.equals("queued")
                                || d.status.equals("paused")) {
                            dismissedPaused.add(d.id);
                            Notify.cancel(this, Notify.idFor(d.id));
                            signatures.remove(Notify.idFor(d.id));
                            lastPostAt.remove(Notify.idFor(d.id));
                            lastStateKey.remove(Notify.idFor(d.id));
                            postedChildren.remove(Notify.idFor(d.id));
                        }
                    manager.stopAll();
                    break;
                case ACTION_RESUME_ALL: dismissedPaused.clear(); manager.startAll(); break;
                case ACTION_DISMISS_ALL:
                    // Swipe-dismiss of the paused aggregate: hide it,
                    // do not cancel the downloads themselves.
                    for (DownloadItem d : manager.liveItems())
                        if (d.status.equals("paused") || d.status.equals("queued"))
                            dismissedPaused.add(d.id);
                    Notify.cancel(this, Notify.ID_SUMMARY);
                    signatures.remove(Notify.ID_SUMMARY);
                    lastPostAt.remove(Notify.ID_SUMMARY);
                    lastStateKey.remove(Notify.ID_SUMMARY);
                    break;
            }
        }
        boolean anyWork = reconcile();
        // Every startForegroundService() call must be answered with
        // startForeground(), even if work turns out to be paused-only.
        // But re-posting a placeholder after Cancel resurrected the
        // notification the user just dismissed (reported bug), so when
        // nothing is left: satisfy the contract, remove it, stop.
        if (!foreground && lastAnyActive) ensureForeground(placeholderNotification());
        else if (!foreground && !anyWork) satisfyFgsContractAndStop();
        // paused-only: single plain notification already posted by
        // reconcile; do not satisfy-and-stop (that cancelled it).
        return START_STICKY;
    }

    @Override public IBinder onBind(Intent intent) { return null; }

    @Override public void onDestroy() {
        running = false;
        handler.removeCallbacks(tick);
        if (manager != null) manager.removeObserver(this);
        if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
        super.onDestroy();
    }

    @Override public void onChanged() {
        handler.post(() -> {
            if (reconcilePending) return;
            reconcilePending = true;
            handler.postDelayed(() -> {
                reconcilePending = false;
                reconcile();
            }, 250);
        });
    }

    // ------------------------------------------------------------- events

    @Override public void onCompleted(DownloadItem item) {
        Notify.cancel(this, Notify.idFor(item.id));
        postedChildren.remove(Notify.idFor(item.id));
        signatures.remove(Notify.idFor(item.id));
        lastPostAt.remove(Notify.idFor(item.id));
        lastStateKey.remove(Notify.idFor(item.id));
        if (!manager.settings().notifications()) { reconcile(); return; }
        I18n i18n = I18n.get(this);
        Notification.Builder b = Notify.builder(this, Notify.CH_COMPLETED)
                .setCategory(Notification.CATEGORY_STATUS)
                .setContentTitle(i18n.t("Download complete"))
                .setContentText(item.fileName)
                .setSubText(Format.bytes(item.totalSize > 0 ? item.totalSize : item.downloaded))
                .setAutoCancel(true)
                .setContentIntent(openFileIntent(item));
        post(Notify.completedIdFor(item.id), b.build(), "done" + item.id);
        reconcile();
    }

    @Override public void onFailed(DownloadItem item) {
        if (!manager.settings().notifications()) { reconcile(); return; }
        I18n i18n = I18n.get(this);
        Notification.Builder b = Notify.builder(this, Notify.CH_ALERTS)
                .setCategory(Notification.CATEGORY_ERROR)
                .setContentTitle(i18n.t("Failed") + ": " + item.fileName)
                .setContentText(item.error == null ? "" : item.error)
                .setStyle(new Notification.BigTextStyle()
                        .bigText(item.error == null ? "" : item.error))
                .setAutoCancel(true)
                .setContentIntent(detailsIntent(item.id));
        b.addAction(action(R.drawable.ic_rotate_ccw, i18n.t("Retry"),
                ACTION_RESUME, item.id));
        post(Notify.errorIdFor(item.id), b.build(),
                "err" + item.id + item.error);
        reconcile();
    }

    @Override public void onChecksum(DownloadItem item, boolean ok) {
        if (!manager.settings().notifications()) return;
        I18n i18n = I18n.get(this);
        Notification n = Notify.builder(this, Notify.CH_ALERTS)
                .setCategory(Notification.CATEGORY_STATUS)
                .setContentTitle(i18n.t(ok ? "Checksum verified" : "Checksum mismatch"))
                .setContentText(item.fileName)
                .setAutoCancel(true)
                .setContentIntent(detailsIntent(item.id)).build();
        post(Notify.checksumIdFor(item.id), n, "sum" + item.id + ok);
    }

    @Override public void onQueueFinished(com.sepehr.prism.data.Models.DownloadQueue queue) {
        if (!manager.settings().notifications()) return;
        I18n i18n = I18n.get(this);
        Notification n = Notify.builder(this, Notify.CH_COMPLETED)
                .setCategory(Notification.CATEGORY_STATUS)
                .setContentTitle(i18n.t("Queue finished"))
                .setContentText(queue.name)
                .setAutoCancel(true)
                .setContentIntent(mainIntent()).build();
        post(Notify.queueIdFor(queue.id), n, "queue" + queue.id);
    }

    // ---------------------------------------------------------- reconcile

    /**
     * Make the notification shade exactly mirror live download state.
     * Desired set: active (downloading/connecting), queued and paused
     * downloads. Completed/failed/trashed children are cancelled.
     */
    /** True when any download notification should exist. */
    private boolean reconcile() {
        if (manager == null) return false;
        List<DownloadItem> items = manager.liveItems();
        List<DownloadItem> active = new ArrayList<>();
        List<DownloadItem> waiting = new ArrayList<>(); // queued + paused
        for (DownloadItem d : items) {
            if (d.isActive() || manager.isRunning(d.id)) active.add(d);
            else if (d.status.equals("queued") || d.status.equals("paused"))
                waiting.add(d);
        }
        // A dismissed (cancelled) download stays dismissed while it is
        // winding down or paused; only a genuine new run (active and
        // not pausing, e.g. Resume tapped in-app) clears it. The old
        // unconditional clear resurrected cancelled notifications on
        // the very next reconcile.
        for (DownloadItem d : active)
            if (!manager.isPausing(d.id)
                    && (d.status.equals("downloading")
                        || d.status.equals("connecting")))
                dismissedPaused.remove(d.id);
        active.removeIf(d -> dismissedPaused.contains(d.id)
                && manager.isPausing(d.id));
        waiting.removeIf(d -> dismissedPaused.contains(d.id));
        boolean anyWork = !active.isEmpty() || !waiting.isEmpty();
        Set<Integer> desired = new HashSet<>();

        if (!anyWork) {
            cancelStaleChildren(desired);
            lastAnyActive = false;
            if (foreground) {
                stopForeground(true);
                foreground = false;
            }
            // Explicit cancel too: updates posted via notify() after
            // startForeground are not always removed by
            // stopForeground alone (cancel-all left it behind).
            Notify.cancel(this, Notify.ID_SUMMARY);
            signatures.remove(Notify.ID_SUMMARY); lastPostAt.remove(Notify.ID_SUMMARY); lastStateKey.remove(Notify.ID_SUMMARY);
            return false;
        }

        // Exactly ONE ongoing download notification for the whole
        // app, always the same id (Notify.ID_SUMMARY), updated in
        // place. Per-download children + summary stacked up as ~20
        // separate notifications for part files (Sepehr's report:
        // "suddenly 20 notifications arrive for the app, but you can
        // modify the previous notification"). No group, no children;
        // the island payload rides this single notification only.
        int relevant = active.size() + waiting.size();
        Notification n; String sig;
        if (relevant == 1) {
            DownloadItem d = !active.isEmpty() ? active.get(0) : waiting.get(0);
            n = downloadNotification(d, true, false);
            sig = signature(d, true, false);
        } else {
            n = aggregateNotification(active, waiting);
            sig = summarySignature(active, waiting);
        }
        if (!active.isEmpty()) {
            postForeground(n, sig);
        } else {
            // Nothing running: the single paused/queued notification
            // stays (plain), foreground service must not linger.
            if (foreground) {
                stopForeground(true);
                foreground = false;
                signatures.remove(Notify.ID_SUMMARY); lastPostAt.remove(Notify.ID_SUMMARY); lastStateKey.remove(Notify.ID_SUMMARY);
            }
            post(Notify.ID_SUMMARY, n, sig);
        }
        cancelStaleChildren(desired); // legacy child ids from <=1.3.0
        lastAnyActive = !active.isEmpty();
        return anyWork;
    }

    /** startForegroundService() contract without leaving a notification
     *  behind: post, immediately remove, stop. */
    private void satisfyFgsContractAndStop() {
        ensureForeground(placeholderNotification());
        stopForeground(true);
        foreground = false;
        signatures.remove(Notify.ID_SUMMARY);
        lastPostAt.remove(Notify.ID_SUMMARY);
        lastStateKey.remove(Notify.ID_SUMMARY);
        Notify.cancel(this, Notify.ID_SUMMARY);
        if (shouldStop()) stopSelf();
    }

    private void cancelStaleChildren(Set<Integer> desired) {
        for (Integer nid : new ArrayList<>(postedChildren)) {
            if (!desired.contains(nid)) {
                Notify.cancel(this, nid);
                signatures.remove(nid);
                lastPostAt.remove(nid);
                lastStateKey.remove(nid);
                postedChildren.remove(nid);
            }
        }
        postedChildren.addAll(desired);
    }

    private String signature(DownloadItem d, boolean primary, boolean grouped) {
        // Quantized on purpose: raw downloaded bytes/speed changed on
        // every 250ms progress callback, so the "skip identical" check
        // never skipped and notifications re-posted back-to-back
        // (reported spam). Percent + 64KiB speed buckets are what the
        // user can actually see change.
        int pct = d.totalSize > 0 ? (int) d.percent() : -1;
        // Percent ONLY: speed/ETA in the signature forced a re-post
        // (and a HyperIsland re-expansion) every second. Unknown
        // total: coarse 64MiB buckets so it still moves occasionally.
        long doneBucket = pct >= 0 ? 0 : d.downloaded / 67108864;
        // primary/grouped belong to the STATE part: losing the summary
        // (grouped -> plain paused) or gaining it must re-post at once,
        // otherwise the identical-content skip leaves a grouped child
        // with no summary and HyperOS synthesizes the auto-summary
        // (second, unopenable island) this release removes.
        return stateKey(d) + "|" + primary + "|" + grouped + "#"
                + pct + "|" + doneBucket
                + "|" + (d.fileName == null ? 0 : d.fileName.hashCode())
                + "|" + manager.settings().hyperIsland();
    }

    /** State part of a signature: changes post immediately, progress
     *  within the same state is capped at 1 per 5s, percent-only. */
    private String stateKey(DownloadItem d) {
        return d.id + "|" + d.status + "|" + manager.isPausing(d.id)
                + "|" + manager.isRunning(d.id);
    }

    private String summarySignature(List<DownloadItem> active,
                                    List<DownloadItem> waiting) {
        // State = membership+statuses (posts immediately); content =
        // overall integer percent only (5s cap). Speed/ETA never
        // force a post. Unknown totals: coarse 64MiB bucket.
        StringBuilder state = new StringBuilder("agg");
        long done = 0, total = 0;
        for (DownloadItem d : active) {
            state.append('|').append(d.id).append(':').append(d.status);
            done += d.downloaded;
            if (d.totalSize > 0) total += d.totalSize;
        }
        for (DownloadItem d : waiting) {
            state.append('|').append(d.id).append(':').append(d.status);
            done += d.downloaded;
            if (d.totalSize > 0) total += d.totalSize;
        }
        long content = total > 0 ? Math.min(100, done * 100 / total)
                : -(done / 67108864) - 1;
        return state + "#" + content + "|" + manager.settings().hyperIsland();
    }

    // ------------------------------------------------------- notification

    private Notification downloadNotification(DownloadItem d, boolean primary, boolean grouped) {
        I18n i18n = I18n.get(this);
        boolean running = d.isActive() || manager.isRunning(d.id);
        boolean pausing = manager.isPausing(d.id);
        long speed = running ? d.speedBps : 0;
        int pct = d.totalSize > 0 ? (int) d.percent() : -1;
        String statusLine = statusLine(d, running, pausing, speed, pct);
        String speedLine = running && speed > 0
                ? Format.speed(speed)
                        + (d.totalSize > 0
                                ? " · " + Format.eta(d.totalSize - d.downloaded, speed)
                                : "")
                : "";

        Notification.Builder b = Notify.builder(this, Notify.CH_DOWNLOADS)
                .setContentTitle(d.fileName)
                .setContentText(statusLine)
                .setSubText(pct >= 0 ? pct + "%" : i18n.t(statusKey(d, running)))
                .setContentIntent(detailsIntent(d.id))
                .setOngoing(running)
                .setOnlyAlertOnce(true)
                .setDeleteIntent(serviceIntent(ACTION_CANCEL, d.id))
                .setShowWhen(false);
        if (pct >= 0) b.setProgress(100, pct, false);
        else if (running) b.setProgress(0, 0, true);

        List<HyperIslandPayload.Action> islandActions = new ArrayList<>();
        Map<String, PendingIntent> islandIntents = new HashMap<>();
        Map<String, String> islandTitles = new HashMap<>();
        if (running && !pausing) {
            b.addAction(action(R.drawable.ic_pause, i18n.t("Pause"),
                    ACTION_PAUSE, d.id));
            islandActions.add(new HyperIslandPayload.Action(
                    HyperIslandPayload.ACTION_PAUSE, i18n.t("Pause"), 3));
            islandIntents.put(HyperIslandPayload.ACTION_PAUSE,
                    serviceIntent(ACTION_PAUSE, d.id));
            islandTitles.put(HyperIslandPayload.ACTION_PAUSE, i18n.t("Pause"));
        } else {
            b.addAction(action(R.drawable.ic_play, i18n.t("Resume"),
                    ACTION_RESUME, d.id));
            islandActions.add(new HyperIslandPayload.Action(
                    HyperIslandPayload.ACTION_RESUME, i18n.t("Resume"), 3));
            islandIntents.put(HyperIslandPayload.ACTION_RESUME,
                    serviceIntent(ACTION_RESUME, d.id));
            islandTitles.put(HyperIslandPayload.ACTION_RESUME, i18n.t("Resume"));
        }
        b.addAction(action(R.drawable.ic_x, i18n.t("Cancel"),
                ACTION_CANCEL, d.id));
        islandActions.add(new HyperIslandPayload.Action(
                HyperIslandPayload.ACTION_CANCEL, i18n.t("Cancel"), 3));
        islandIntents.put(HyperIslandPayload.ACTION_CANCEL,
                serviceIntent(ACTION_CANCEL, d.id));
        islandTitles.put(HyperIslandPayload.ACTION_CANCEL, i18n.t("Cancel"));

        // Promoted-ongoing (Live Update capsule) ONLY on the island
        // owner; promoting every child spawned extra capsules.
        if (primary && running)
            Notify.applyLiveUpdate(b, pct >= 0 ? pct + "%" : Format.speed(speed));
        Notification n = b.build();
        if (primary && HyperIsland.shouldAttach(this, manager.settings().hyperIsland())) {
            String json = HyperIslandPayload.download(
                    d.fileName, statusLine, speedLine, pct, islandActions);
            HyperIsland.attach(this, n, json, islandActions,
                    islandIntents, islandTitles);
        }
        return n;
    }

    private Notification aggregateNotification(List<DownloadItem> active,
                                             List<DownloadItem> waiting) {
        I18n i18n = I18n.get(this);
        long speed = manager.totalSpeed();
        long done = 0, total = 0;
        boolean anyActive = !active.isEmpty();
        List<DownloadItem> all = new ArrayList<>(active);
        all.addAll(waiting);
        for (DownloadItem d : all) {
            done += d.downloaded;
            if (d.totalSize > 0) total += d.totalSize;
        }
        int pct = total > 0 ? (int) Math.min(100, done * 100 / total) : -1;
        String title = i18n.t(anyActive ? "Downloading" : "Paused")
                + " · " + all.size();
        String text = Format.bytes(done)
                + (total > 0 ? " / " + Format.bytes(total) : "")
                + " · " + Format.speed(speed)
                + (waiting.isEmpty() ? "" : " · " + waiting.size() + " "
                        + i18n.t("waiting"));
        Notification.Builder b = Notify.builder(this, Notify.CH_DOWNLOADS)
                .setContentTitle(title)
                .setContentText(text)
                .setSubText(pct >= 0 ? pct + "%" : "")
                .setContentIntent(mainIntent())
                .setOngoing(anyActive)
                .setOnlyAlertOnce(true)
                .setDeleteIntent(serviceIntent(ACTION_DISMISS_ALL, -1))
                .setShowWhen(false);
        if (pct >= 0) b.setProgress(100, pct, false);
        else b.setProgress(0, 0, true);
        if (anyActive) {
            b.addAction(action(R.drawable.ic_pause, i18n.t("Pause all"),
                    ACTION_PAUSE_ALL, -1));
        } else {
            b.addAction(action(R.drawable.ic_play, i18n.t("Resume all"),
                    ACTION_RESUME_ALL, -1));
        }
        b.addAction(action(R.drawable.ic_x, i18n.t("Cancel all"),
                ACTION_CANCEL_ALL, -1));
        Notification.InboxStyle inbox = new Notification.InboxStyle();
        for (DownloadItem d : all)
            inbox.addLine((d.totalSize > 0 ? (int) d.percent() + "% " : "")
                    + d.fileName);
        b.setStyle(inbox);
        if (anyActive)
            Notify.applyLiveUpdate(b, pct >= 0 ? pct + "%" : Format.speed(speed));
        Notification n = b.build();
        if (HyperIsland.shouldAttach(this, manager.settings().hyperIsland())
                && anyActive) {
            List<HyperIslandPayload.Action> acts = new ArrayList<>();
            acts.add(new HyperIslandPayload.Action(
                    HyperIslandPayload.ACTION_PAUSE, i18n.t("Pause all"), 3));
            Map<String, PendingIntent> intents = new HashMap<>();
            intents.put(HyperIslandPayload.ACTION_PAUSE,
                    serviceIntent(ACTION_PAUSE_ALL, -1));
            acts.add(new HyperIslandPayload.Action(
                    HyperIslandPayload.ACTION_CANCEL, i18n.t("Cancel all"), 3));
            intents.put(HyperIslandPayload.ACTION_CANCEL,
                    serviceIntent(ACTION_CANCEL_ALL, -1));
            Map<String, String> titles = new HashMap<>();
            titles.put(HyperIslandPayload.ACTION_PAUSE, i18n.t("Pause all"));
            titles.put(HyperIslandPayload.ACTION_CANCEL, i18n.t("Cancel all"));
            String json = HyperIslandPayload.download(
                    title, text, Format.speed(speed), pct, acts);
            HyperIsland.attach(this, n, json, acts, intents, titles);
        }
        return n;
    }

    private String statusKey(DownloadItem d, boolean running) {
        if (running) return "Downloading";
        switch (d.status) {
            case "paused": return "Paused";
            case "queued": return "Queued";
            case "connecting": return "Connecting";
            default: return "Downloading";
        }
    }

    private String statusLine(DownloadItem d, boolean running, boolean pausing,
                              long speed, int pct) {
        I18n i18n = I18n.get(this);
        StringBuilder s = new StringBuilder();
        if (pausing) s.append(i18n.t("Pausing")).append(" · ");
        else if (!running) s.append(i18n.t(statusKey(d, false))).append(" · ");
        s.append(Format.bytes(d.downloaded));
        if (d.totalSize > 0) s.append(" / ").append(Format.bytes(d.totalSize));
        if (running && speed > 0) {
            s.append(" · ").append(Format.speed(speed));
            if (d.totalSize > 0)
                s.append(" · ").append(Format.eta(d.totalSize - d.downloaded, speed));
        }
        return s.toString();
    }

    private Notification placeholderNotification() {
        I18n i18n = I18n.get(this);
        return Notify.builder(this, Notify.CH_DOWNLOADS)
                .setContentTitle("Prism")
                .setContentText(i18n.t("Downloading"))
                .setContentIntent(mainIntent())
                .setOngoing(true).setOnlyAlertOnce(true)
                .setShowWhen(false)
                .setProgress(0, 0, true)
                .build();
    }

    // ------------------------------------------------------------- posting

    private void post(int id, Notification n, String signature) {
        String state = signature;
        if (signature != null) {
            int hash = signature.indexOf('#');
            if (hash >= 0) state = signature.substring(0, hash);
        }
        long now = System.currentTimeMillis();
        Long last = lastPostAt.get(id);
        if (!NotificationPolicy.shouldPost(signatures.get(id),
                lastStateKey.get(id), last == null ? 0 : last,
                signature, state, now)) return;
        NotificationManager nm = Notify.manager(this);
        if (nm == null) return;
        try {
            nm.notify(id, n);
            signatures.put(id, signature);
            lastPostAt.put(id, now);
            lastStateKey.put(id, state);
        } catch (Exception ignored) {}
    }

    private void postForeground(Notification n, String signature) {
        if (!foreground) {
            ensureForeground(n);
            signatures.put(Notify.ID_SUMMARY, signature);
            lastPostAt.put(Notify.ID_SUMMARY, System.currentTimeMillis());
            if (signature != null) {
                int hash = signature.indexOf('#');
                lastStateKey.put(Notify.ID_SUMMARY,
                        hash >= 0 ? signature.substring(0, hash) : signature);
            }
        } else {
            post(Notify.ID_SUMMARY, n, signature);
        }
    }

    private void ensureForeground(Notification n) {
        try {
            if (Build.VERSION.SDK_INT >= 34)
                startForeground(Notify.ID_SUMMARY, n,
                        android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
            else if (Build.VERSION.SDK_INT >= 29)
                startForeground(Notify.ID_SUMMARY, n,
                        android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
            else startForeground(Notify.ID_SUMMARY, n);
            foreground = true;
        } catch (Exception ignored) {
            // FGS start restrictions (background/timeout): downloads keep
            // running in-process; plain notifications still post.
            foreground = false;
            post(Notify.ID_SUMMARY, n, null);
        }
    }

    // -------------------------------------------------------------- intents

    private PendingIntent mainIntent() {
        Intent open = new Intent(this, MainActivity.class);
        open.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        return PendingIntent.getActivity(this, 0, open,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    private PendingIntent detailsIntent(long id) {
        Intent open = new Intent(this, DetailsActivity.class);
        open.putExtra("id", id);
        open.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        return PendingIntent.getActivity(this, (int) (id % 100000) + 700000, open,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    private PendingIntent openFileIntent(DownloadItem item) {
        if (item.targetUri != null && !item.targetUri.isEmpty()) {
            Intent view = new Intent(Intent.ACTION_VIEW);
            view.setDataAndType(Uri.parse(item.targetUri), Storage.mimeOf(item.fileName));
            view.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                    | Intent.FLAG_ACTIVITY_NEW_TASK);
            try {
                return PendingIntent.getActivity(this,
                        (int) (item.id % 100000) + 800000, view,
                        PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            } catch (Exception ignored) {}
        }
        Intent open = new Intent(this, MainActivity.class);
        open.putExtra("completedId", item.id);
        open.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        return PendingIntent.getActivity(this, (int) (item.id % 100000) + 800000, open,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    private PendingIntent serviceIntent(String act, long id) {
        Intent i = new Intent(this, DownloadService.class).setAction(act);
        if (id >= 0) i.putExtra("id", id);
        int slot = ACTION_PAUSE.equals(act) ? 1
                : ACTION_RESUME.equals(act) ? 2
                : ACTION_CANCEL.equals(act) ? 3
                : ACTION_PAUSE_ALL.equals(act) ? 4
                : ACTION_CANCEL_ALL.equals(act) ? 6 : 5;
        int request = (int) (Math.floorMod(id, 100000) * 10 + slot);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE;
        // Resume must be able to (re)start the foreground service from
        // the shade even when the service has stopped (paused state).
        if (Build.VERSION.SDK_INT >= 26
                && (ACTION_RESUME.equals(act) || ACTION_RESUME_ALL.equals(act)))
            return PendingIntent.getForegroundService(this, request, i, flags);
        return PendingIntent.getService(this, request, i, flags);
    }

    private Notification.Action action(int icon, String title, String act, long id) {
        return new Notification.Action.Builder(
                Icon.createWithResource(this, icon), title,
                serviceIntent(act, id)).build();
    }
}
