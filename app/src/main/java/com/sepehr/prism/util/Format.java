package com.sepehr.prism.util;

import java.text.SimpleDateFormat;
import java.util.*;

/** Formatting copied from upstream app/src/lib/format.ts. */
public final class Format {
    private Format() {}
    private static final String[] UNITS = {"B", "KB", "MB", "GB", "TB"};
    private static final ThreadLocal<SimpleDateFormat> TIME_FMT =
            ThreadLocal.withInitial(() -> new SimpleDateFormat("HH:mm", Locale.getDefault()));
    private static final ThreadLocal<SimpleDateFormat> DATE_FMT =
            ThreadLocal.withInitial(() -> new SimpleDateFormat("d MMM yyyy", Locale.getDefault()));
    private static final ThreadLocal<Locale> FMT_LOCALE =
            ThreadLocal.withInitial(Locale::getDefault);

    public static String bytes(long n) {
        if (n < 0) return "—";
        if (n < 1024) return n + " B";
        double v = n; int i = 0;
        while (v >= 1024 && i < UNITS.length - 1) { v /= 1024; i++; }
        return String.format(Locale.US, v >= 100 ? "%.0f %s" : "%.1f %s", v, UNITS[i]);
    }

    /** Compact count: 950, 12.3k, 4.5M (HF downloads/likes). */
    public static String count(Long n) {
        if (n == null) return "0";
        long v = n;
        if (v < 1000) return String.valueOf(v);
        if (v < 1_000_000)
            return String.format(Locale.US, v < 10_000 ? "%.1fk" : "%.0fk",
                    v / 1000.0);
        return String.format(Locale.US, "%.1fM", v / 1_000_000.0);
    }

    public static String speed(long bps) {
        return bps <= 0 ? "—" : bytes(bps) + "/s";
    }

    /** Stat-card speed: an explicit 0 B/s reads better than a bare dash. */
    public static String speedOrZero(long bps) {
        return bps <= 0 ? "0 B/s" : bytes(bps) + "/s";
    }

    /**
     * One-line filename for cards: keep the head and the meaningful tail
     * (part number + extension), cutting at a separator boundary instead of
     * mid-word. "Arma.3.Ultimate…part23.rar", not "Arma.3.Ulti...ir.part23.rar".
     */
    public static String displayName(String name, int maxChars) {
        if (name == null) return "";
        if (name.length() <= maxChars) return name;
        // Tail: from the last part/CD marker if present, else extension + a
        // few chars before it.
        String lower = name.toLowerCase(Locale.ROOT);
        int tailStart = -1;
        for (String marker : new String[]{".part", "_part", "-part", " part",
                ".cd", "_cd", "-cd"}) {
            int i = lower.lastIndexOf(marker);
            if (i > 0) tailStart = Math.max(tailStart, i + 1);
        }
        if (tailStart < 0) {
            int dot = name.lastIndexOf('.');
            tailStart = dot > 0 ? Math.max(0, dot - 6) : name.length() - 10;
        }
        String tail = name.substring(Math.max(0, tailStart));
        int headBudget = maxChars - tail.length() - 1;
        if (headBudget < 6) { // tail alone is long: keep its end
            if (maxChars <= 1) return "…";
            return "…" + name.substring(Math.max(0, name.length() - (maxChars - 1)));
        }
        String head = name.substring(0, headBudget);
        int cut = Math.max(head.lastIndexOf('.'),
                Math.max(head.lastIndexOf('_'),
                        Math.max(head.lastIndexOf('-'), head.lastIndexOf(' '))));
        if (cut >= 6) head = head.substring(0, cut);
        head = head.replaceAll("[._\\- ]+$", "");
        tail = tail.replaceAll("^[._\\- ]+", "");
        return head + "…" + tail;
    }

    public static String duration(long secs) {
        if (secs < 0) return "—";
        if (secs < 60) return secs + "s";
        long m = secs / 60;
        if (m < 60) return m + "m " + String.format(Locale.US, "%02d", secs % 60) + "s";
        long h = m / 60;
        if (h < 24) return h + "h " + String.format(Locale.US, "%02d", m % 60) + "m";
        return (h / 24) + "d " + (h % 24) + "h";
    }

    public static String eta(long remainingBytes, long bps) {
        if (bps <= 0 || remainingBytes < 0) return "—";
        return duration(remainingBytes / bps);
    }

    public static String date(long ms, boolean jalali) {
        return date(ms, jalali, "Today", "Yesterday");
    }

    public static String date(long ms, boolean jalali,
                              String todayLabel, String yesterdayLabel) {
        if (ms <= 0) return "—";
        Calendar now = Calendar.getInstance();
        Calendar c = Calendar.getInstance(); c.setTimeInMillis(ms);
        Locale cur = Locale.getDefault();
        if (!cur.equals(FMT_LOCALE.get())) {
            FMT_LOCALE.set(cur);
            TIME_FMT.set(new SimpleDateFormat("HH:mm", cur));
            DATE_FMT.set(new SimpleDateFormat("d MMM yyyy", cur));
        }
        Date d = new Date(ms);
        String time = TIME_FMT.get().format(d);
        if (sameDay(now, c)) return todayLabel + " " + time;
        now.add(Calendar.DAY_OF_YEAR, -1);
        if (sameDay(now, c)) return yesterdayLabel + " " + time;
        if (jalali) return Jalali.format(ms);
        return DATE_FMT.get().format(d);
    }

    private static boolean sameDay(Calendar a, Calendar b) {
        return a.get(Calendar.YEAR) == b.get(Calendar.YEAR)
            && a.get(Calendar.DAY_OF_YEAR) == b.get(Calendar.DAY_OF_YEAR);
    }

    /** Jalali (Persian) calendar conversion, as upstream lib/jalali.ts provides for fa. */
    public static final class Jalali {
        private static final String[] MONTHS = {"فروردین","اردیبهشت","خرداد","تیر","مرداد","شهریور",
            "مهر","آبان","آذر","دی","بهمن","اسفند"};
        public static String format(long ms) {
            Calendar c = Calendar.getInstance(); c.setTimeInMillis(ms);
            int[] j = toJalali(c.get(Calendar.YEAR), c.get(Calendar.MONTH) + 1, c.get(Calendar.DAY_OF_MONTH));
            return j[2] + " " + MONTHS[j[1] - 1] + " " + j[0];
        }
        static int[] toJalali(int gy, int gm, int gd) {
            int[] gdm = {0,31,59,90,120,151,181,212,243,273,304,334};
            int jy = gy <= 1600 ? 0 : 979;
            gy -= gy <= 1600 ? 621 : 1600;
            int gy2 = gm > 2 ? gy + 1 : gy;
            int days = 365 * gy + (gy2 + 3) / 4 - (gy2 + 99) / 100 + (gy2 + 399) / 400
                    - 80 + gd + gdm[gm - 1];
            jy += 33 * (days / 12053); days %= 12053;
            jy += 4 * (days / 1461); days %= 1461;
            if (days > 365) { jy += (days - 1) / 365; days = (days - 1) % 365; }
            int jm = days < 186 ? 1 + days / 31 : 7 + (days - 186) / 30;
            int jd = 1 + (days < 186 ? days % 31 : (days - 186) % 30);
            return new int[]{jy, jm, jd};
        }
    }
}
