package com.sepehr.prism.service;

import android.Manifest;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.provider.Settings;
import com.sepehr.prism.R;
import com.sepehr.prism.i18n.I18n;
import java.lang.reflect.Method;

/**
 * Notification plumbing shared by the download service and the UI.
 *
 * Channel ids are versioned (_v2) on purpose: the original "downloads"
 * channel was created with IMPORTANCE_LOW and Android never lets an app
 * raise a channel's importance afterwards — on MIUI/HyperOS that made
 * the download notification silent/minimized ("doesn't work at all").
 * Fresh channels at IMPORTANCE_DEFAULT (silent, no vibration) are the
 * only fix; the legacy channel is deleted.
 */
public final class Notify {
    private Notify() {}

    public static final String CH_DOWNLOADS = "downloads_v2";
    public static final String CH_COMPLETED = "completed_v2";
    public static final String CH_ALERTS = "alerts_v2";
    private static final String CH_LEGACY = "downloads";

    public static final int ID_SUMMARY = 1001;
    public static final String GROUP = "com.sepehr.prism.DOWNLOADS";
    public static final int LIME = 0xFFC8F542;

    public static int idFor(long downloadId) {
        return 20000 + (int) Math.floorMod(downloadId, 70000);
    }
    // Single in-place ids: 23 part files finishing must not stack
    // 23 completion (or error) notifications; each new one replaces
    // the previous.
    public static int completedIdFor(long downloadId) { return 100000; }
    public static int errorIdFor(long downloadId) { return 200000; }
    public static int checksumIdFor(long downloadId) {
        return 300000 + (int) Math.floorMod(downloadId, 70000);
    }
    public static int queueIdFor(long queueId) {
        return 400000 + (int) Math.floorMod(queueId, 70000);
    }

    public static NotificationManager manager(Context ctx) {
        return ctx.getSystemService(NotificationManager.class);
    }

    /** Create/refresh channels. Safe to call on every service start. */
    public static void ensureChannels(Context ctx) {
        NotificationManager nm = manager(ctx);
        if (nm == null || Build.VERSION.SDK_INT < 26) return;
        try { nm.deleteNotificationChannel(CH_LEGACY); } catch (Exception ignored) {}
        I18n i18n = I18n.get(ctx);
        NotificationChannel downloads = new NotificationChannel(CH_DOWNLOADS,
                i18n.t("Downloads"), NotificationManager.IMPORTANCE_DEFAULT);
        downloads.setDescription(i18n.t("Download progress"));
        downloads.setSound(null, null);
        downloads.enableVibration(false);
        downloads.setShowBadge(false);
        downloads.setLockscreenVisibility(Notification.VISIBILITY_PUBLIC);
        nm.createNotificationChannel(downloads);

        NotificationChannel completed = new NotificationChannel(CH_COMPLETED,
                i18n.t("Download complete"), NotificationManager.IMPORTANCE_DEFAULT);
        completed.setShowBadge(true);
        completed.setLockscreenVisibility(Notification.VISIBILITY_PUBLIC);
        nm.createNotificationChannel(completed);

        NotificationChannel alerts = new NotificationChannel(CH_ALERTS,
                i18n.t("Download alerts"), NotificationManager.IMPORTANCE_DEFAULT);
        alerts.setShowBadge(true);
        alerts.setLockscreenVisibility(Notification.VISIBILITY_PUBLIC);
        nm.createNotificationChannel(alerts);
    }

    /** POST_NOTIFICATIONS granted (or pre-Android-13, where it is implicit). */
    public static boolean permissionGranted(Context ctx) {
        return Build.VERSION.SDK_INT < 33
                || ctx.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                        == PackageManager.PERMISSION_GRANTED;
    }

    /** Notifications actually visible: permission + app-level toggle +
     *  the downloads channel not switched off by the user. */
    public static boolean visible(Context ctx) {
        if (!permissionGranted(ctx)) return false;
        NotificationManager nm = manager(ctx);
        if (nm == null) return false;
        try {
            if (!nm.areNotificationsEnabled()) return false;
            if (Build.VERSION.SDK_INT >= 26) {
                NotificationChannel ch = nm.getNotificationChannel(CH_DOWNLOADS);
                if (ch != null && ch.getImportance() == NotificationManager.IMPORTANCE_NONE)
                    return false;
            }
        } catch (Exception ignored) {}
        return true;
    }

    public static Notification.Builder builder(Context ctx, String channel) {
        Notification.Builder b = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(ctx, channel)
                : new Notification.Builder(ctx);
        return b.setSmallIcon(R.drawable.ic_stat_prism)
                .setColor(LIME)
                .setVisibility(Notification.VISIBILITY_PUBLIC)
                .setCategory(Notification.CATEGORY_PROGRESS);
    }

    public static void cancel(Context ctx, int id) {
        NotificationManager nm = manager(ctx);
        if (nm != null) try { nm.cancel(id); } catch (Exception ignored) {}
    }

    /** Remove every notification tied to one download (delete/trash). */
    public static void cancelForDownload(Context ctx, long downloadId) {
        cancel(ctx, idFor(downloadId));
        cancel(ctx, completedIdFor(downloadId));
        cancel(ctx, errorIdFor(downloadId));
        cancel(ctx, checksumIdFor(downloadId));
    }

    /**
     * Android 16 Live Updates (promoted ongoing notifications) via
     * reflection so the app still builds/runs on older SDKs: short
     * critical text (percent/speed) shows in the status-bar capsule on
     * Pixel and HyperOS 3.1+. Harmless no-op elsewhere.
     */
    public static void applyLiveUpdate(Notification.Builder b, String shortText) {
        try {
            Method promoted = Notification.Builder.class.getMethod(
                    "setRequestPromotedOngoing", boolean.class);
            promoted.invoke(b, true);
        } catch (Exception ignored) {}
        try {
            Method critical = Notification.Builder.class.getMethod(
                    "setShortCriticalText", String.class);
            critical.invoke(b, shortText);
        } catch (Exception ignored) {}
    }

    // ---------------------------------------------------------- settings

    public static Intent notificationSettingsIntent(Context ctx) {
        Intent i;
        if (Build.VERSION.SDK_INT >= 26) {
            i = new Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS);
            i.putExtra(Settings.EXTRA_APP_PACKAGE, ctx.getPackageName());
        } else {
            i = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.parse("package:" + ctx.getPackageName()));
        }
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        return i;
    }

    /** MIUI/HyperOS autostart editor, with app-settings fallback. */
    public static Intent autostartIntent(Context ctx) {
        try {
            Intent i = new Intent();
            i.setComponent(new ComponentName("com.miui.securitycenter",
                    "com.miui.permcenter.autostart.AutoStartManagementActivity"));
            if (ctx.getPackageManager().resolveActivity(i, 0) != null) {
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                return i;
            }
        } catch (Exception ignored) {}
        Intent i = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.parse("package:" + ctx.getPackageName()));
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        return i;
    }

    public static Intent batteryIntent(Context ctx) {
        try {
            Intent i = new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    Uri.parse("package:" + ctx.getPackageName()));
            if (ctx.getPackageManager().resolveActivity(i, 0) != null) {
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                return i;
            }
        } catch (Exception ignored) {}
        Intent i = new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS);
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        return i;
    }
}
