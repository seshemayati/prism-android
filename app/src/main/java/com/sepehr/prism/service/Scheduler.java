package com.sepehr.prism.service;

import android.app.*;
import android.content.*;
import android.os.Build;
import com.sepehr.prism.core.Schedule;
import com.sepehr.prism.data.Models.DownloadQueue;

/**
 * Queue scheduler alarms (upstream scheduler.rs driven by AlarmManager
 * instead of a ticker): one alarm per queue for its next start/stop
 * moment. Exact alarms when the user granted SCHEDULE_EXACT_ALARM
 * (Android 12+), otherwise setAndAllowWhileIdle inexact — the schedule
 * still fires, possibly a few minutes late under Doze. Rescheduled on
 * BOOT_COMPLETED, after every firing, and whenever a schedule is saved.
 */
public final class Scheduler {
    private Scheduler() {}
    public static final String ACTION_FIRE = "com.sepehr.prism.SCHEDULE_FIRE";

    public static void rescheduleAll(Context ctx) {
        Manager manager = Manager.get(ctx);
        for (DownloadQueue q : manager.db().queues()) reschedule(ctx, q);
    }

    public static void reschedule(Context ctx, DownloadQueue q) {
        AlarmManager am = (AlarmManager) ctx.getSystemService(Context.ALARM_SERVICE);
        if (am == null) return;
        am.cancel(pendingIntent(ctx, q.id, true));
        am.cancel(pendingIntent(ctx, q.id, false)); // stale stop alarm
        long[] next = q.schedule.nextTrigger(System.currentTimeMillis());
        if (next == null) return;
        PendingIntent fire = pendingIntent(ctx, q.id, next[1] == 1);
        try {
            if (Build.VERSION.SDK_INT >= 31 && am.canScheduleExactAlarms()) {
                am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, next[0], fire);
            } else if (Build.VERSION.SDK_INT >= 23) {
                am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, next[0], fire);
            } else {
                am.set(AlarmManager.RTC_WAKEUP, next[0], fire);
            }
        } catch (SecurityException e) {
            // Exact-alarm permission revoked between check and set.
            try {
                am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, next[0], fire);
            } catch (Exception ignored) {}
        }
    }

    private static PendingIntent pendingIntent(Context ctx, long queueId, boolean start) {
        Intent i = new Intent(ctx, ScheduleReceiver.class);
        i.setAction(ACTION_FIRE);
        i.putExtra("queueId", queueId);
        i.putExtra("start", start);
        return PendingIntent.getBroadcast(ctx, (int) ((queueId * 2 + (start ? 1 : 0)) & 0x7fffffff), i,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    /** Applies a fired start/stop moment, then arms the next one. */
    public static void fire(Context ctx, long queueId, boolean start) {
        Manager manager = Manager.get(ctx);
        DownloadQueue queue = null;
        for (DownloadQueue q : manager.db().queues()) if (q.id == queueId) queue = q;
        if (queue == null) return;
        if (start) {
            manager.startQueue(queueId, queue.schedule.retryFailed);
            DownloadService.start(ctx);
        } else {
            manager.stopQueue(queueId);
        }
        // Once-schedules disable themselves after their start fired.
        if (start && queue.schedule.onceDate != null
                && !queue.schedule.onceDate.isEmpty()
                && queue.schedule.nextStart(System.currentTimeMillis()) < 0) {
            queue.schedule.enabled = false;
            manager.db().updateQueue(queue);
        }
        reschedule(ctx, queue);
    }

    /** Boot receiver (exported in manifest; system broadcasts only). */
    public static final class BootReceiver extends BroadcastReceiver {
        @Override public void onReceive(Context ctx, Intent intent) {
            if (intent == null) return;
            String action = intent.getAction();
            if (Intent.ACTION_BOOT_COMPLETED.equals(action)
                    || "android.intent.action.QUICKBOOT_POWERON".equals(action)) {
                final Context app = ctx.getApplicationContext();
                final PendingResult pending = goAsync();
                Thread t = new Thread(() -> {
                    try {
                        Manager manager = Manager.get(app);
                        manager.recover();
                        java.util.List<DownloadQueue> queues = manager.db().queues();
                        for (DownloadQueue q : queues) reschedule(app, q);
                        // Catch-up: a start moment missed by <30 min while off
                        // fires now (upstream CATCH_UP).
                        long now = System.currentTimeMillis();
                        for (DownloadQueue q : queues) {
                            boolean[] due = q.schedule.due(now - Schedule.CATCH_UP_MS, now);
                            if (due[0] || q.schedule.shouldBeRunning(now))
                                fire(app, q.id, true);
                            else if (due[1]) fire(app, q.id, false);
                        }
                    } finally {
                        pending.finish();
                    }
                }, "prism-boot");
                t.setDaemon(true);
                t.start();
            }
        }
    }

    /** Alarm receiver (not exported: other apps cannot fire queues).
     *  fire() does DB work (queues, start/stop, reschedule), so it runs
     *  off the main thread via goAsync like the boot receiver. */
    public static final class ScheduleReceiver extends BroadcastReceiver {
        @Override public void onReceive(Context ctx, Intent intent) {
            if (intent == null || !ACTION_FIRE.equals(intent.getAction())) return;
            final Context app = ctx.getApplicationContext();
            final long queueId = intent.getLongExtra("queueId", -1);
            final boolean start = intent.getBooleanExtra("start", true);
            final PendingResult pending = goAsync();
            Thread t = new Thread(() -> {
                try { fire(app, queueId, start); }
                finally { pending.finish(); }
            }, "prism-schedule");
            t.setDaemon(true);
            t.start();
        }
    }
}
