package com.sepehr.prism.core;

import com.sepehr.prism.data.Models.DownloadItem;
import java.util.*;

/**
 * Download-list filter/sort as one O(n log n) pass (Phase 5 hardening):
 * the main list used to re-scan and re-sort ad hoc on every progress tick.
 * Pure logic so the 10k-item timing sanity test runs in-process.
 */
public final class ListPrep {
    private ListPrep() {}

    /**
     * @param filter all|unfinished|finished|trash|cat:&lt;key&gt;|queue:&lt;id&gt;
     * @param query  lower-cased search text, "" for none
     * @param sortBy added|name|size|status|progress|speed
     */
    public static List<DownloadItem> visible(List<DownloadItem> all,
                                             String filter, String query,
                                             String sortBy) {
        List<DownloadItem> out = new ArrayList<>(all.size());
        String q = query == null ? "" : query;
        for (DownloadItem d : all) {
            if (!matchesFilter(d, filter)) continue;
            if (!q.isEmpty()) {
                String name = d.fileName == null ? ""
                        : d.fileName.toLowerCase(Locale.ROOT);
                String url = d.url == null ? ""
                        : d.url.toLowerCase(Locale.ROOT);
                if (!name.contains(q) && !url.contains(q)) continue;
            }
            out.add(d);
        }
        Collections.sort(out, comparator(sortBy));
        return out;
    }

    static boolean matchesFilter(DownloadItem d, String filter) {
        if (filter == null) filter = "all";
        switch (filter) {
            case "all": return !d.status.equals("trashed");
            case "unfinished":
                return !d.isFinished() && !d.status.equals("trashed");
            case "finished": return d.isFinished();
            case "trash": return d.status.equals("trashed");
            default:
                if (filter.startsWith("cat:"))
                    return filter.substring(4).equals(d.categoryId)
                            && !d.status.equals("trashed");
                if (filter.startsWith("queue:")) {
                    try {
                        return d.queueId == Long.parseLong(filter.substring(6))
                                && !d.status.equals("trashed");
                    } catch (NumberFormatException e) { return false; }
                }
                return !d.status.equals("trashed");
        }
    }

    public static Comparator<DownloadItem> comparator(String sortBy) {
        if (sortBy == null) sortBy = "added";
        switch (sortBy) {
            case "name":
                return new Comparator<DownloadItem>() {
                    @Override public int compare(DownloadItem a, DownloadItem b) {
                        return AllLinks.naturalCompare(lower(a.fileName), lower(b.fileName));
                    }
                };
            case "size":
                return new Comparator<DownloadItem>() {
                    @Override public int compare(DownloadItem a, DownloadItem b) {
                        return Long.compare(b.totalSize, a.totalSize);
                    }
                };
            case "status":
                return new Comparator<DownloadItem>() {
                    @Override public int compare(DownloadItem a, DownloadItem b) {
                        return a.status.compareTo(b.status);
                    }
                };
            case "progress":
                return new Comparator<DownloadItem>() {
                    @Override public int compare(DownloadItem a, DownloadItem b) {
                        return Double.compare(b.percent(), a.percent());
                    }
                };
            case "speed":
                return new Comparator<DownloadItem>() {
                    @Override public int compare(DownloadItem a, DownloadItem b) {
                        return Long.compare(b.speedBps, a.speedBps);
                    }
                };
            default: // added, newest first (upstream table order)
                return new Comparator<DownloadItem>() {
                    @Override public int compare(DownloadItem a, DownloadItem b) {
                        // Same-minute batch (part series): ascending part
                        // order, not part23 first. Older batches stay
                        // newest-first.
                        if (Math.abs(a.addedAt - b.addedAt) < 2_000) {
                            int n = AllLinks.naturalCompare(
                                    lower(a.fileName), lower(b.fileName));
                            if (n != 0 && sameSeries(a, b)) return n;
                        }
                        int c = Long.compare(b.addedAt, a.addedAt);
                        return c != 0 ? c : Long.compare(b.id, a.id);
                    }
                };
        }
    }

    private static final java.util.regex.Pattern PART_PATTERN = java.util.regex.Pattern.compile(
            "(part|cd)[._ -]?\\d+|\\.\\d{3}$");

    private static boolean sameSeries(DownloadItem a, DownloadItem b) {
        String x = lower(a.fileName), y = lower(b.fileName);
        // Only true part series (partN/CDn/.001), not any similar names.
        if (!PART_PATTERN.matcher(x).find() || !PART_PATTERN.matcher(y).find()) return false;
        int i = 0;
        while (i < Math.min(x.length(), y.length()) && x.charAt(i) == y.charAt(i)) i++;
        return i >= 8; // shared prefix: same release/series
    }

    private static String lower(String s) {
        return s == null ? "" : s.toLowerCase(Locale.ROOT);
    }

    /** Sidebar counts in one pass: {unfinished, finished, trashed}. */
    public static int[] counts(List<DownloadItem> all,
                               Map<String, Integer> catCounts,
                               Map<Long, Integer> queueCounts) {
        int unfinished = 0, finished = 0, trashed = 0;
        for (DownloadItem d : all) {
            if (d.status.equals("trashed")) { trashed++; continue; }
            if (d.isFinished()) finished++; else unfinished++;
            if (catCounts != null) {
                Integer n = catCounts.get(d.categoryId);
                catCounts.put(d.categoryId, n == null ? 1 : n + 1);
            }
            if (queueCounts != null) {
                Integer n = queueCounts.get(d.queueId);
                queueCounts.put(d.queueId, n == null ? 1 : n + 1);
            }
        }
        return new int[]{unfinished, finished, trashed};
    }
}
