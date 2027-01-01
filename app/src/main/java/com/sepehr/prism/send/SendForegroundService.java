package com.sepehr.prism.send;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import com.sepehr.prism.i18n.I18n;
import com.sepehr.prism.ui.SendActivity;
import com.sepehr.prism.util.Format;

/**
 * Foreground service while Prism Send listens/transfers: keeps discovery,
 * the receive server and transfers alive with the screen off, shows
 * progress, and stops the engine once the Send screen is closed and no
 * transfer is running (upstream listens only while its window is open).
 */
public final class SendForegroundService extends Service {
    private static final String CHANNEL = "prism-send-fg";
    private static final int NOTIF_ID = 7100;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private SendEngine engine;
    private PowerManager.WakeLock wakeLock;
    private boolean foreground;

    public static void start(Context ctx) {
        try {
            Intent i = new Intent(ctx, SendForegroundService.class);
            if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i);
            else ctx.startService(i);
        } catch (Exception ignored) {}
    }

    @Override public void onCreate() {
        super.onCreate();
        engine = SendEngine.get(this);
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (nm != null && Build.VERSION.SDK_INT >= 26) {
            NotificationChannel ch = new NotificationChannel(CHANNEL,
                    "Prism Send", NotificationManager.IMPORTANCE_LOW);
            ch.setShowBadge(false);
            nm.createNotificationChannel(ch);
        }
        try {
            PowerManager pm = getSystemService(PowerManager.class);
            if (pm != null) {
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK,
                        "prism:send");
                wakeLock.setReferenceCounted(false);
            }
        } catch (Exception ignored) {}
        update();
        handler.postDelayed(tick, 1000);
    }

    private final Runnable tick = new Runnable() {
        @Override public void run() {
            if (!engine.isRunning()
                    || (!engine.isUiOpen() && !engine.anyActiveTransfer())) {
                if (engine.isRunning() && !engine.isUiOpen())
                    engine.stop();
                releaseWakeLock();
                stopForeground(true);
                foreground = false;
                stopSelf();
                return;
            }
            update();
            handler.postDelayed(this, 1000);
        }
    };

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        update();
        return START_STICKY;
    }

    @Override public IBinder onBind(Intent intent) { return null; }

    @Override public void onDestroy() {
        handler.removeCallbacksAndMessages(null);
        releaseWakeLock();
        super.onDestroy();
    }

    private void releaseWakeLock() {
        try {
            if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
        } catch (Exception ignored) {}
    }

    private void update() {
        SendEngine.Status status = engine.status();
        SendEngine.Transfer active = null;
        for (SendEngine.Transfer t : engine.transfers())
            if (t.state.isActive()) { active = t; break; }
        try {
            if (active != null && wakeLock != null && !wakeLock.isHeld())
                wakeLock.acquire(60L * 60 * 1000);
            if (active == null) releaseWakeLock();
        } catch (Exception ignored) {}

        I18n i18n = I18n.get(this);
        Intent open = new Intent(this, SendActivity.class);
        open.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        PendingIntent pi = PendingIntent.getActivity(this, 78, open,
                PendingIntent.FLAG_UPDATE_CURRENT
                        | PendingIntent.FLAG_IMMUTABLE);
        Notification.Builder b = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, CHANNEL)
                : new Notification.Builder(this);
        b.setSmallIcon(android.R.drawable.stat_sys_upload)
                .setContentTitle(i18n.t("Prism Send"))
                .setContentIntent(pi)
                .setOngoing(true).setOnlyAlertOnce(true);
        if (active != null) {
            String verb = "in".equals(active.direction)
                    ? i18n.t("Receiving… {percent}%",
                            "percent", percent(active))
                    : i18n.t("Sending… {percent}%",
                            "percent", percent(active));
            b.setContentText(active.device.alias + " · " + verb + " · "
                    + Format.speed(active.speed));
            if (active.total > 0)
                b.setProgress(100, percent(active), false);
            else b.setProgress(0, 0, true);
        } else {
            String network = status.interfaces.isEmpty() ? ""
                    : status.interfaces.get(0);
            b.setContentText(network.isEmpty()
                    ? status.alias
                    : i18n.t("Ready to receive · {network}",
                            "network", network));
            b.setProgress(0, 0, false);
        }
        Notification n = b.build();
        if (!foreground) {
            try {
                if (Build.VERSION.SDK_INT >= 34)
                    startForeground(NOTIF_ID, n,
                            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
                else startForeground(NOTIF_ID, n);
                foreground = true;
            } catch (Exception ignored) {
                // FGS restrictions: keep running in-process, still notify.
                foreground = false;
                NotificationManager nm =
                        getSystemService(NotificationManager.class);
                if (nm != null) nm.notify(NOTIF_ID, n);
            }
        } else {
            NotificationManager nm =
                    getSystemService(NotificationManager.class);
            if (nm != null) nm.notify(NOTIF_ID, n);
        }
    }

    private static int percent(SendEngine.Transfer t) {
        if (t.total <= 0) return 0;
        return (int) Math.min(100, t.done * 100 / t.total);
    }
}
