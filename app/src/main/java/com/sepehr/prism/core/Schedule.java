package com.sepehr.prism.core;

import java.util.*;

/**
 * Per-queue schedule, mirroring upstream model.rs Schedule + scheduler.rs:
 * enabled, start/stop "HH:MM", ISO weekdays 1=Mon..7=Sun (empty = every
 * day), onceDate "YYYY-MM-DD", retryFailed, onComplete. Desktop post
 * actions (exit/sleep/hibernate/shutdown/lock/command) are dropped on
 * Android; onComplete is none|notify|stopQueue. Pure time logic:
 * next-trigger computation and crossing detection with the upstream
 * 30-minute catch-up window.
 */
public final class Schedule {
    public boolean enabled;
    public String startTime;   // "HH:MM" or null
    public String stopTime;    // "HH:MM" or null
    public List<Integer> days = new ArrayList<>(); // ISO 1..7, empty = daily
    public String onceDate;    // "YYYY-MM-DD" or null
    public boolean retryFailed;
    public String onComplete = "none"; // none|notify|stopQueue

    public static final long CATCH_UP_MS = 30L * 60 * 1000;

    public String daysCsv() {
        StringBuilder b = new StringBuilder();
        for (int d : days) { if (b.length() > 0) b.append(','); b.append(d); }
        return b.toString();
    }
    public static List<Integer> parseDays(String csv) {
        List<Integer> out = new ArrayList<>();
        if (csv != null) for (String p : csv.split(",")) {
            try {
                int d = Integer.parseInt(p.trim());
                if (d >= 1 && d <= 7 && !out.contains(d)) out.add(d);
            } catch (Exception ignored) {}
        }
        Collections.sort(out);
        return out;
    }

    /** ISO weekday (1=Mon..7=Sun) of a Calendar. */
    public static int isoDay(Calendar c) {
        int dow = c.get(Calendar.DAY_OF_WEEK); // 1=Sun..7=Sat
        return dow == Calendar.SUNDAY ? 7 : dow - 1;
    }

    public boolean runsOn(Calendar day) {
        if (onceDate != null && !onceDate.isEmpty()) {
            String d = String.format(Locale.ROOT, "%04d-%02d-%02d",
                    day.get(Calendar.YEAR), day.get(Calendar.MONTH) + 1,
                    day.get(Calendar.DAY_OF_MONTH));
            return onceDate.equals(d);
        }
        return days.isEmpty() || days.contains(isoDay(day));
    }

    /** Next moment (start or stop) strictly after now; -1 if none in 15 days.
     *  Returns {epochMs, isStart?1:0}. */
    public long[] nextTrigger(long nowMs) {
        if (!enabled) return null;
        long best = -1; int bestIsStart = 0;
        for (int which = 0; which < 2; which++) {
            String t = which == 0 ? startTime : stopTime;
            long m = nextMoment(t, nowMs);
            if (m > 0 && (best < 0 || m < best)) { best = m; bestIsStart = which == 0 ? 1 : 0; }
        }
        return best < 0 ? null : new long[]{best, bestIsStart};
    }

    public long nextStart(long nowMs) {
        return enabled ? nextMoment(startTime, nowMs) : -1;
    }

    private long nextMoment(String time, long nowMs) {
        int[] hm = parseTime(time);
        if (hm == null) return -1;
        if (onceDate != null && !onceDate.isEmpty()) {
            String[] dp = onceDate.trim().split("-");
            if (dp.length != 3) return -1;
            try {
                int y = Integer.parseInt(dp[0]);
                int mo = Integer.parseInt(dp[1]) - 1;
                int dayOfMonth = Integer.parseInt(dp[2]);
                Calendar moment = Calendar.getInstance();
                moment.setLenient(false);
                moment.set(Calendar.YEAR, y);
                moment.set(Calendar.MONTH, mo);
                moment.set(Calendar.DAY_OF_MONTH, dayOfMonth);
                moment.set(Calendar.HOUR_OF_DAY, hm[0]);
                moment.set(Calendar.MINUTE, hm[1]);
                moment.set(Calendar.SECOND, 0);
                moment.set(Calendar.MILLISECOND, 0);
                long ms = moment.getTimeInMillis();
                return ms > nowMs ? ms : -1;
            } catch (Exception e) {
                return -1;
            }
        }
        Calendar base = Calendar.getInstance();
        base.setTimeInMillis(nowMs);
        for (int d = 0; d < 15; d++) {
            Calendar day = (Calendar) base.clone();
            day.add(Calendar.DAY_OF_YEAR, d);
            if (!runsOn(day)) continue;
            Calendar moment = (Calendar) day.clone();
            moment.set(Calendar.HOUR_OF_DAY, hm[0]);
            moment.set(Calendar.MINUTE, hm[1]);
            moment.set(Calendar.SECOND, 0);
            moment.set(Calendar.MILLISECOND, 0);
            if (moment.getTimeInMillis() > nowMs) return moment.getTimeInMillis();
        }
        return -1;
    }

    /** Upstream due(): moments in (prev, now], prev clamped to now-CATCH_UP. */
    public boolean[] due(long prevMs, long nowMs) {
        boolean[] out = {false, false};
        if (!enabled || nowMs <= prevMs) return out;
        long prev = Math.max(prevMs, nowMs - CATCH_UP_MS);
        out[0] = crossed(startTime, prev, nowMs);
        out[1] = crossed(stopTime, prev, nowMs);
        return out;
    }

    private boolean crossed(String time, long prev, long now) {
        int[] hm = parseTime(time);
        if (hm == null) return false;
        Calendar day = Calendar.getInstance();
        day.setTimeInMillis(prev);
        day.set(Calendar.HOUR_OF_DAY, 0); day.set(Calendar.MINUTE, 0);
        day.set(Calendar.SECOND, 0); day.set(Calendar.MILLISECOND, 0);
        while (day.getTimeInMillis() <= now) {
            Calendar moment = (Calendar) day.clone();
            moment.set(Calendar.HOUR_OF_DAY, hm[0]);
            moment.set(Calendar.MINUTE, hm[1]);
            long m = moment.getTimeInMillis();
            if (m > prev && m <= now && runsOn(day)) return true;
            day.add(Calendar.DAY_OF_YEAR, 1);
        }
        return false;
    }

    /** True if now is inside the scheduled window (boot catch-up). */
    public boolean shouldBeRunning(long nowMs) {
        if (!enabled) return false;
        int[] st = parseTime(startTime), sp = parseTime(stopTime);
        if (st == null) return false;
        Calendar now = Calendar.getInstance();
        now.setTimeInMillis(nowMs);
        int mins = now.get(Calendar.HOUR_OF_DAY) * 60 + now.get(Calendar.MINUTE);
        int start = st[0] * 60 + st[1];
        if (sp == null) return runsOn(now) && mins >= start;
        int stop = sp[0] * 60 + sp[1];
        if (stop > start) return runsOn(now) && mins >= start && mins < stop;
        // Overnight window: evening of a run day, or early morning after one.
        if (mins >= start) return runsOn(now);
        if (mins < stop) {
            Calendar yesterday = (Calendar) now.clone();
            yesterday.add(Calendar.DAY_OF_YEAR, -1);
            return runsOn(yesterday);
        }
        return false;
    }

    public static int[] parseTime(String s) {
        if (s == null) return null;
        String[] p = s.trim().split(":");
        if (p.length < 2) return null;
        try {
            int h = Integer.parseInt(p[0]), m = Integer.parseInt(p[1]);
            if (h < 0 || h > 23 || m < 0 || m > 59) return null;
            return new int[]{h, m};
        } catch (Exception e) { return null; }
    }

    public static String formatTime(int h, int m) {
        return String.format(Locale.ROOT, "%02d:%02d", h, m);
    }
}
