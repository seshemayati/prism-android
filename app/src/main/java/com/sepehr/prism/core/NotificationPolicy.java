package com.sepehr.prism.core;

/**
 * Pure notification decisions (unit-tested on JVM): exactly one
 * HyperIsland/Live-Update owner at a time, grouping only when a real
 * summary exists, and progress-only updates at most once per
 * MIN_INTERVAL_MS with identical-content skip. On HyperOS every
 * re-post (even same-id, onlyAlertOnce) re-expands the HyperIsland,
 * so progress posts are rare: callers put only the integer percent
 * in the content signature — speed/ETA text never forces a post.
 * State transitions post immediately.
 */
public final class NotificationPolicy {
    private NotificationPolicy() {}

    public enum IslandOwner { NONE, SINGLE, SUMMARY }

    public static final long MIN_INTERVAL_MS = 5000;

    /** Single active download and nothing waiting: that download's
     *  foreground notification carries the island. Any other running
     *  mix: only the summary does. Nothing running: no island. */
    public static IslandOwner islandOwner(int active, int waiting) {
        if (active <= 0) return IslandOwner.NONE;
        if (active == 1 && waiting == 0) return IslandOwner.SINGLE;
        return IslandOwner.SUMMARY;
    }

    /** Children join the group only when a summary is actually posted;
     *  grouping without a summary makes Android/HyperOS synthesize an
     *  auto-summary (the second, unopenable island/notification). */
    public static boolean useGroup(int active, int waiting) {
        return islandOwner(active, waiting) == IslandOwner.SUMMARY;
    }

    /** signature = full content identity; state = transition identity.
     *  Identical content never re-posts (island payload included via
     *  the caller's quantized signature). Progress within one state is
     *  capped at 1/sec; a state change posts immediately. */
    public static boolean shouldPost(String lastSignature, String lastState,
                                     long lastPostAt, String signature,
                                     String state, long now) {
        if (signature != null && signature.equals(lastSignature)) return false;
        if (lastPostAt > 0 && now - lastPostAt < MIN_INTERVAL_MS
                && state != null && state.equals(lastState)) return false;
        return true;
    }
}
