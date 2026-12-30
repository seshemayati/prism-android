package com.sepehr.prism.service;

import android.app.*;
import android.content.*;
import android.os.*;
import com.sepehr.prism.data.Models.DownloadItem;
import com.sepehr.prism.i18n.I18n;
import com.sepehr.prism.ui.MainActivity;
import com.sepehr.prism.util.Format;
import java.util.List;

/** Foreground service: downloads survive activity close; progress notification
 *  with pause/resume/cancel; completion/failure notifications. */
public final class DownloadService extends Service implements Manager.Observer {
    public static final String ACTION_PAUSE = "com.sepehr.prism.PAUSE";
    public static final String ACTION_RESUME = "com.sepehr.prism.RESUME";
    public static final String ACTION_CANCEL = "com.sepehr.prism.CANCEL";
    private static final String CHANNEL = "downloads";
    private static final int NOTIF_ID = 1001;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private Manager manager;
    private boolean foreground;
    private boolean updatePending;
    private PowerManager.WakeLock wakeLock;

    public static void start(Context ctx) {
        try {
            Intent i = new Intent(ctx, DownloadService.class);
            if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i);
            else ctx.startService(i);
        } catch (Exception ignored) {}
    }

    @Override public void onCreate() {
        super.onCreate();
        manager = Manager.get(this);
        manager.recover();
        manager.addObserver(this);
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (nm != null && Build.VERSION.SDK_INT >= 26) {
            NotificationChannel ch = new NotificationChannel(CHANNEL, "Downloads",
                    NotificationManager.IMPORTANCE_LOW);
            ch.setShowBadge(false);
            nm.createNotificationChannel(ch);
        }
        // startForegroundService() contract: must call startForeground()
        // within a few seconds even if no download is active yet (queued
        // only / all paused), otherwise Android kills the app with
        // ForegroundServiceDidNotStartInTimeException.
        ensureForeground(placeholderNotification());
        updateNotification();
        handler.postDelayed(tick, 1000);
    }

    private final Runnable tick = new Runnable() {
        @Override public void run() {
            updateNotification();
            updateWakeLock();
            if (!manager.anyRunning() && !manager.hasStarting()
                    && !hasAdmissibleQueued()) {
                stopForeground(true);
                foreground = false;
                stopSelf();
                return;
            }
            handler.postDelayed(this, 1000);
        }
    };

    private boolean hasQueued() {
        for (DownloadItem d : manager.db().downloads())
            if (d.status.equals("queued")) return true;
        return false;
    }

    /** Queued work that can actually be admitted (its queue is running). */
    private boolean hasAdmissibleQueued() {
        java.util.Set<Long> stopped = new java.util.HashSet<>();
        for (com.sepehr.prism.data.Models.DownloadQueue q : manager.db().queues())
            if (!q.running) stopped.add(q.id);
        for (DownloadItem d : manager.db().downloads())
            if (d.status.equals("queued") && !stopped.contains(d.queueId))
                return true;
        return false;
    }

    /** CPU wake lock while downloads run (screen-off stalls otherwise). */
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
            if (id >= 0) {
                switch (intent.getAction()) {
                    case ACTION_PAUSE: manager.pause(id); break;
                    case ACTION_RESUME: manager.resume(id); break;
                    case ACTION_CANCEL: manager.cancel(id); break;
                }
            }
        }
        updateNotification();
        return START_STICKY;
    }

    @Override public IBinder onBind(Intent intent) { return null; }

    @Override public void onDestroy() {
        handler.removeCallbacks(tick);
        if (manager != null) manager.removeObserver(this);
        super.onDestroy();
    }

    @Override public void onChanged() {
        // Coalesce progress ticks: the 1s tick already refreshes the
        // notification; onChanged only needs a trailing update.
        handler.post(() -> {
            if (updatePending) return;
            updatePending = true;
            handler.postDelayed(() -> {
                updatePending = false;
                updateNotification();
            }, 1000);
        });
    }

    @Override public void onCompleted(DownloadItem item) {
        if (!manager.settings().notifications()) return;
        I18n i18n = I18n.get(this);
        Intent open = new Intent(this, MainActivity.class);
        open.putExtra("completedId", item.id);
        open.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        PendingIntent pi = PendingIntent.getActivity(this, (int) item.id, open,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Notification n = builder()
                .setContentTitle(i18n.t("Download complete"))
                .setContentText(item.fileName)
                .setContentIntent(pi).setAutoCancel(true).build();
        notify((int) (2000 + item.id % 100000), n);
    }

    @Override public void onFailed(DownloadItem item) {
        if (!manager.settings().notifications()) return;
        I18n i18n = I18n.get(this);
        Notification n = builder()
                .setContentTitle(i18n.t("Failed") + ": " + item.fileName)
                .setContentText(item.error).setAutoCancel(true).build();
        notify((int) (3000 + item.id % 100000), n);
    }

    @Override public void onChecksum(DownloadItem item, boolean ok) {
        if (!manager.settings().notifications()) return;
        I18n i18n = I18n.get(this);
        Notification n = builder()
                .setContentTitle(i18n.t(ok ? "Checksum verified" : "Checksum mismatch"))
                .setContentText(item.fileName).setAutoCancel(true).build();
        notify((int) (4000 + item.id % 100000), n);
    }

    @Override public void onQueueFinished(com.sepehr.prism.data.Models.DownloadQueue queue) {
        if (!manager.settings().notifications()) return;
        I18n i18n = I18n.get(this);
        Notification n = builder()
                .setContentTitle(i18n.t("Queue finished"))
                .setContentText(queue.name).setAutoCancel(true).build();
        notify((int) (5000 + queue.id % 100000), n);
    }

    private Notification.Builder builder() {
        Notification.Builder b = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, CHANNEL)
                : new Notification.Builder(this);
        return b.setSmallIcon(android.R.drawable.stat_sys_download)
                .setColor(0xFFC8F542); // Noir lime
    }

    private void notify(int id, Notification n) {
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (nm != null) nm.notify(id, n);
    }

    private void updateNotification() {
        List<DownloadItem> items = manager.db().downloads();
        DownloadItem current = null;
        int active = 0;
        for (DownloadItem d : items) if (d.isActive() || manager.isRunning(d.id)) {
            active++;
            if (current == null) current = d;
        }
        if (current == null) {
            // Nothing active: keep the placeholder only while queued work
            // may still be admitted; the tick stops the service otherwise.
            if (!hasQueued() && foreground) {
                stopForeground(true); foreground = false;
            }
            return;
        }
        I18n i18n = I18n.get(this);
        Intent open = new Intent(this, MainActivity.class);
        open.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        PendingIntent contentPi = PendingIntent.getActivity(this, 0, open,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        long speed = manager.totalSpeed();
        String text = Format.bytes(current.downloaded)
                + (current.totalSize > 0 ? " / " + Format.bytes(current.totalSize) : "")
                + " · " + Format.speed(speed)
                + (active > 1 ? " · +" + (active - 1) : "");
        Notification.Builder b = builder()
                .setContentTitle(current.fileName)
                .setContentText(text)
                .setContentIntent(contentPi)
                .setOngoing(true).setOnlyAlertOnce(true);
        if (current.totalSize > 0)
            b.setProgress(100, (int) current.percent(), false);
        else b.setProgress(0, 0, true);
        b.addAction(action(android.R.drawable.ic_media_pause, i18n.t("Pause"), ACTION_PAUSE, current.id));
        b.addAction(action(android.R.drawable.ic_media_play, i18n.t("Resume"), ACTION_RESUME, current.id));
        b.addAction(action(android.R.drawable.ic_menu_close_clear_cancel, i18n.t("Cancel"), ACTION_CANCEL, current.id));
        Notification n = b.build();
        if (!foreground) ensureForeground(n);
        else notify(NOTIF_ID, n);
    }

    private Notification placeholderNotification() {
        I18n i18n = I18n.get(this);
        Intent open = new Intent(this, MainActivity.class);
        open.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        PendingIntent pi = PendingIntent.getActivity(this, 0, open,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        return builder()
                .setContentTitle("Prism")
                .setContentText(i18n.t("Downloading"))
                .setContentIntent(pi)
                .setOngoing(true).setOnlyAlertOnce(true)
                .setProgress(0, 0, true)
                .build();
    }

    private void ensureForeground(Notification n) {
        try {
            if (Build.VERSION.SDK_INT >= 34)
                startForeground(NOTIF_ID, n,
                        android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
            else startForeground(NOTIF_ID, n);
            foreground = true;
        } catch (Exception ignored) {
            // FGS start restrictions (background/timeout): downloads keep
            // running in-process; notification updates still post.
            foreground = false;
        }
    }

    private Notification.Action action(int icon, String title, String act, long id) {
        Intent i = new Intent(this, DownloadService.class).setAction(act).putExtra("id", id);
        int slot = ACTION_PAUSE.equals(act) ? 1 : ACTION_RESUME.equals(act) ? 2 : 3;
        PendingIntent pi = PendingIntent.getService(this, (int) (id * 10 + slot), i,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        return new Notification.Action.Builder(
                android.graphics.drawable.Icon.createWithResource(this, icon), title, pi).build();
    }
}
