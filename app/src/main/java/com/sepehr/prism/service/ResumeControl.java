package com.sepehr.prism.service;

import java.util.HashSet;
import java.util.Set;

/**
 * Pause/resume intent bookkeeping for Manager (pure Java, unit-tested).
 *
 * The device bug this fixes: tapping Resume while the previous run was
 * still winding down (workers finishing a read, retry backoff, probe in
 * flight — or, for protocol runners, between the paused callback and
 * the thread actually stopping) was silently dropped because the old
 * engine was still "running". The download then stayed paused forever.
 * Symmetrically, tapping Resume while a start was still in its async
 * "connecting" phase admitted a second engine for the same file.
 *
 * Manager owns the database status; this class only remembers intent:
 *  - starting: an async start task is in flight for the id (no engine
 *    in the map yet), so admission must not start it twice and a pause
 *    recorded meanwhile must be honoured by that task.
 *  - pendingResume: the user asked to resume while the old run was
 *    winding down; when the terminal paused/failed callback lands,
 *    Manager consumes this and re-queues instead of staying paused.
 */
public final class ResumeControl {

    public enum Resume {
        /** Nothing running or starting: queue it and pump. */
        START,
        /** Old run is winding down: remembered; re-queue when it stops. */
        AFTER_PAUSE,
        /** Async start in flight (maybe paused during connecting):
         *  undo the pause; that same start task will run it. */
        UNPAUSE_STARTING,
        /** Already downloading and not pausing: nothing to do. */
        ALREADY_RUNNING
    }

    private final Set<Long> starting = new HashSet<>();
    private final Set<Long> pendingResume = new HashSet<>();

    /** Claim the async start slot; false when a start is already in flight. */
    public synchronized boolean markStarting(long id) {
        return starting.add(id);
    }

    public synchronized void clearStarting(long id) {
        starting.remove(id);
    }

    public synchronized boolean isStarting(long id) {
        return starting.contains(id);
    }

    public synchronized Set<Long> startingIds() {
        return new HashSet<>(starting);
    }

    public synchronized Resume onResume(long id, boolean engineRunning,
                                        boolean enginePausing) {
        if (engineRunning && enginePausing) {
            pendingResume.add(id);
            return Resume.AFTER_PAUSE;
        }
        if (engineRunning) return Resume.ALREADY_RUNNING;
        if (starting.contains(id)) {
            pendingResume.add(id);
            return Resume.UNPAUSE_STARTING;
        }
        return Resume.START;
    }

    /** An explicit pause wins over any remembered resume. */
    public synchronized void onPause(long id) {
        pendingResume.remove(id);
    }

    /** Terminal paused/failed callback: true = re-queue immediately. */
    public synchronized boolean consumePendingResume(long id) {
        return pendingResume.remove(id);
    }

    public synchronized boolean hasPendingResume(long id) {
        return pendingResume.contains(id);
    }

    /** Item finished/trashed/deleted: forget any remembered resume. */
    public synchronized void clear(long id) {
        pendingResume.remove(id);
    }
}
